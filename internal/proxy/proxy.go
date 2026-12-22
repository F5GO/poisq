// Package proxy реализует прозрачный HTTP Reverse Proxy для Navidrome
// с перехватом поисковых запросов и fan-out объединением результатов.
//
// Данный файл proxy.go конфигурирует защищенный HTTP Reverse Proxy, изоляцию
// диагностических эндпоинтов за флагом EnableDebugAPI, корректную передачу X-Forwarded-* заголовков и поддержку CDN (Cloudflare/Nginx).
package proxy

import (
	"bytes"
	"context"
	"encoding/json"
	"encoding/xml"
	"io"
	"mime"
	"net"
	"net/http"
	"net/http/httputil"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/F5GO/poisq/internal/cache"
	"github.com/F5GO/poisq/internal/cast"
	"github.com/F5GO/poisq/internal/search"
	"github.com/F5GO/poisq/internal/securetransport"
	"github.com/F5GO/poisq/internal/security"
)

// Server инкапсулирует HTTP-обработчик реверс-прокси и вспомогательные сервисы.
type Server struct {
	handler     http.Handler
	cast        http.Handler // трансляция на колонки (poisqCast*); nil — выключена
	biographies effectiveBiographyReader
	bioJobs     biographyRequester
	bioWait     time.Duration
	trusted     []netip.Prefix         // обратные прокси, чьим заголовкам о клиенте верим; пусто — никому
	access      *security.PublicAccess // nil — веб-интерфейс Navidrome закрыт
	secure      http.Handler           // протокол Secure Transport; nil — не подключён
	ipHeader    string                 // заголовок доверенного прокси с адресом клиента
	logins      *loginGuard            // перебор паролей на обычном Subsonic
	hints       *authFailures          // отказы «нужен защищённый вход» по адресу
	bodyTimeout time.Duration
}

// SetSecureTransport подключает обработчик securetransport.PathPrefix. Вызывать до запуска HTTP-сервера.
func (s *Server) SetSecureTransport(h http.Handler) { s.secure = h }

type lanIngressKey struct{}

// LANHandler — тот же прокси для домашнего порта (LAN_LISTEN_ADDR), который FRP не пробрасывает.
// Метка входа ставится здесь, на стороне сервера, по слушающему сокету: заголовками её не подделать.
// На домашнем порту не действуют фильтр веб-интерфейса Navidrome и политика «только защищённый вход».
func (s *Server) LANHandler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		s.ServeHTTP(w, r.WithContext(context.WithValue(r.Context(), lanIngressKey{}, true)))
	})
}

func isLANIngress(r *http.Request) bool {
	v, _ := r.Context().Value(lanIngressKey{}).(bool)
	return v
}

// SetPublicAccess подключает политику публичного входа из Studio. Вызывать до запуска HTTP-сервера.
func (s *Server) SetPublicAccess(a *security.PublicAccess) { s.access = a }

// SetTrustedProxies задаёт адреса обратных прокси. Вызывать до запуска HTTP-сервера.
func (s *Server) SetTrustedProxies(prefixes []netip.Prefix) { s.trusted = prefixes }

// clientSuppliedHeaders описывают клиента (IP, хост, схему, вход по заголовку в Navidrome).
// От прямого клиента их убираем: иначе он подменит IP или войдёт в Navidrome под чужим именем через Remote-User.
var clientSuppliedHeaders = []string{
	"Forwarded", "X-Forwarded-For", "X-Forwarded-Host", "X-Forwarded-Proto", "X-Forwarded-Port", "X-Forwarded-Ssl",
	"X-Real-IP", "True-Client-IP", "CF-Connecting-IP", "CF-Visitor", "Remote-User",
}

// identityHeaders — имя пользователя от прокси входа (ExtAuth.UserHeader в Navidrome). С публичного входа их
// убираем всегда: Navidrome доверяет адресу poisq и впустил бы под любым именем.
var identityHeaders = []string{
	"Remote-User", "X-Remote-User", "X-Forwarded-User", "X-Forwarded-Preferred-Username", "X-Forwarded-Email",
	"X-Auth-Request-User", "X-Auth-Request-Email", "X-Auth-Request-Preferred-Username", "X-Authentik-Username",
	"X-Authentik-Email", "X-WebAuth-User", "X-Token-User-Name", "X-Token-User-Email", "Tailscale-User-Login",
	"Cf-Access-Authenticated-User-Email", "X-Pomerium-Claim-Email", "X-Vouch-User",
}

// SetClientIPHeader задаёт заголовок, который обратный прокси ПЕРЕЗАПИСЫВАЕТ адресом клиента. Остальным заголовкам
// об адресе не верим: прокси передаёт их от клиента как есть. Вызывать до запуска HTTP-сервера.
func (s *Server) SetClientIPHeader(name string) { s.ipHeader = name }

// normalizeClientHeaders оставляет единственный проверенный источник адреса клиента — X-Real-IP.
// Remote-User доступен только на домашнем порту: с публичного входа он дал бы войти под чужим именем.
func (s *Server) normalizeClientHeaders(r *http.Request) {
	if !isLANIngress(r) {
		for _, h := range identityHeaders {
			r.Header.Del(h)
		}
	}
	if !s.trustedPeer(r.RemoteAddr) {
		for _, h := range clientSuppliedHeaders {
			r.Header.Del(h)
		}
		return
	}
	addr, err := netip.ParseAddr(strings.TrimSpace(r.Header.Get(s.ipHeader)))
	for _, h := range []string{"Forwarded", "X-Forwarded-For", "X-Real-IP", "True-Client-IP", "CF-Connecting-IP"} {
		r.Header.Del(h)
	}
	if err == nil {
		r.Header.Set("X-Real-IP", addr.Unmap().WithZone("").String())
	}
}

// LimitKey — адрес клиента для ограничения частоты. IPv6 — по /64: столько адресов есть у каждого абонента.
func LimitKey(r *http.Request) string {
	ip := ExtractClientIP(r)
	if addr, err := netip.ParseAddr(ip); err == nil && addr.Is6() {
		if p, err := addr.Prefix(64); err == nil {
			return p.String()
		}
	}
	return ip
}

func (s *Server) trustedPeer(remoteAddr string) bool {
	ap, err := netip.ParseAddrPort(remoteAddr)
	if err != nil {
		return false
	}
	addr := ap.Addr().Unmap()
	for _, p := range s.trusted {
		if p.Contains(addr) {
			return true
		}
	}
	return false
}

// SetCast подключает эндпоинты трансляции. Вызывать до запуска HTTP-сервера.
func (s *Server) SetCast(h http.Handler) { s.cast = h }

// SetBiographyReader подключает локальную выдачу проверенных биографий.
// Вызывать до запуска HTTP-сервера.
func (s *Server) SetBiographyReader(reader effectiveBiographyReader) { s.biographies = reader }

func (s *Server) SetBiographyCoordinator(requester biographyRequester, wait time.Duration) {
	s.bioJobs = requester
	if wait >= 5*time.Second && wait <= 30*time.Second {
		s.bioWait = wait
	} else {
		s.bioWait = 25 * time.Second
	}
}

// NewServer создает новый экземпляр реверс-прокси сервера с оптимизированным пулом соединений и кэшем.
func NewServer(targetURL *url.URL, engine *search.Engine, dict *search.Dictionary, aliasMgr *search.AliasManager, enableDebugAPI bool) *Server {
	srv := &Server{ipHeader: "X-Real-IP", logins: newLoginGuard(), hints: newAuthFailures(maxHintRefusals), bodyTimeout: defaultBodyTimeout}
	// Высокопроизводительный пул Keep-Alive соединений с Navidrome для мгновенной отдачи ответов
	transport := &http.Transport{
		Proxy: nil,
		DialContext: (&net.Dialer{
			Timeout:   3 * time.Second,
			KeepAlive: 60 * time.Second,
		}).DialContext,
		MaxIdleConns:        200,
		MaxIdleConnsPerHost: 100,
		MaxConnsPerHost:     200,
		IdleConnTimeout:     90 * time.Second,
		DisableCompression:  true, // Navidrome в локальной сети, gzip только тратит процессор
	}

	reverseProxy := httputil.NewSingleHostReverseProxy(targetURL)
	reverseProxy.Transport = transport

	// Настройка Director с безопасной нормализацией заголовков X-Forwarded-* для работы за CDN/Reverse Proxy
	originalDirector := reverseProxy.Director
	director := SetupDirector(targetURL, originalDirector)
	reverseProxy.Director = func(req *http.Request) {
		director(req)
		// Ответ со списком расширений правим на лету, поэтому просим Navidrome не сжимать его (иначе poisq не добавится)
		if isExtensionsPath(req.URL.Path) {
			req.Header.Del("Accept-Encoding")
		}
	}

	// Гарантируем корректные CORS-заголовки для браузера при доступе через CDN/FRP с разными доменами
	reverseProxy.ModifyResponse = func(resp *http.Response) error {
		// Объявляем расширение poisq в getOpenSubsonicExtensions: так приложение узнаёт, что включать надстройку.
		if err := AdvertisePoisqExtension(resp); err != nil {
			return err
		}
		enrichArtistInfoResponseOnDemand(resp, srv.biographies, srv.bioJobs, srv.bioWait)
		if origin := resp.Request.Header.Get("Origin"); origin != "" {
			setCORS(resp.Header, origin)
		} else {
			resp.Header.Add("Vary", "Origin")
		}
		return nil
	}

	memCache := cache.NewMemoryCache(2048, 45*time.Second)
	fanoutMgr := NewFanoutManager(targetURL, transport, memCache)
	castAuth := newNavidromeAuth(targetURL, transport)
	interceptor := NewInterceptor(engine, fanoutMgr, reverseProxy)
	interceptor.verifyNative = castAuth.verifyNative
	interceptor.verify = func(ctx context.Context, params url.Values) bool {
		_, ok := castAuth.verify(ctx, params)
		return ok
	}
	debugHandler := HandleDebugTest(engine, dict)
	aliasHandler := HandleAliasesAPI(aliasMgr)

	// Все входящие запросы проходят централизованную маршрутизацию
	// http.ServeMux здесь не нужен: он отвечает редиректом на неоднозначные пути (..,  //), а их надо отклонять.
	srv.handler = http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// Безопасность: диагностические эндпоинты /_smart/* закрыты по умолчанию в production
		if strings.HasPrefix(r.URL.Path, "/_smart/") {
			if !enableDebugAPI {
				http.NotFound(w, r)
				return
			}

			if strings.HasPrefix(r.URL.Path, "/_smart/test") {
				debugHandler(w, r)
				return
			}
			if strings.HasPrefix(r.URL.Path, "/_smart/aliases") {
				aliasHandler(w, r)
				return
			}
			http.NotFound(w, r)
			return
		}

		// Защищённый протокол обслуживает сам Studio: в Navidrome такие запросы не уходят.
		if strings.HasPrefix(r.URL.Path, securetransport.PathPrefix) {
			if srv.secure == nil {
				http.NotFound(w, r)
				return
			}
			srv.secure.ServeHTTP(w, r)
			return
		}

		// Веб-интерфейс и собственное API Navidrome закрыты, пока их явно не открыли в Studio: :4534 обслуживает только Subsonic.
		lan := isLANIngress(r)
		// При «только защищённом входе» он закрыт всегда: там принимают пароль, а неканонический путь обошёл бы проверку ниже.
		if !lan && (!srv.access.NavidromeWebOpen() || srv.access.RestrictsPlainSubsonic()) && !security.IsSubsonicPath(r.URL.Path, r.URL.RawPath) {
			http.NotFound(w, r)
			return
		}

		// «Только защищённый вход»: обычный Subsonic этих пользователей не принимается; запросы из канала проходят.
		if !lan && strings.HasPrefix(r.URL.Path, "/rest/") && !securetransport.IsChannelRequest(r.Context()) &&
			srv.access.RestrictsPlainSubsonic() {
			if allowed, hint := srv.plainAllowed(r); !allowed {
				// Отказ выдаёт, что имя есть в списке: без предела список аккаунтов перебирался бы.
				client, now := LimitKey(r), time.Now()
				if srv.hints.blocked(client, now) {
					w.WriteHeader(http.StatusTooManyRequests)
					return
				}
				srv.hints.add(client, now)
				writeSubsonicError(w, r, 50, "This account accepts only the secure poisq connection", hint)
				return
			}
		}

		// Перебор паролей: неудачные входы считаются по паре «адрес + имя»; запросы из канала уже авторизованы.
		// Contains, а не HasPrefix: при открытом веб-интерфейсе вход проверяют и пути вида /x/rest/…
		if strings.Contains(r.URL.Path, "/rest/") && !securetransport.IsChannelRequest(r.Context()) {
			params, names, _ := subsonicParams(r)
			if len(params[oversizedForm]) > 0 { // имя за пределом прочитанного прошло бы мимо учёта
				w.WriteHeader(http.StatusRequestEntityTooLarge)
				return
			}
			name := ""
			for i, n := range names {
				if i > 0 && !strings.EqualFold(n, name) { // разные имена в одном запросе: какое возьмёт Navidrome, решать не нам
					w.WriteHeader(http.StatusBadRequest)
					return
				}
				name = n
			}
			for _, cb := range params["callback"] {
				if len(cb) > maxCallbackLen {
					w.WriteHeader(http.StatusBadRequest)
					return
				}
			}
			attempt, ok := srv.logins.begin(r.Context(), LimitKey(r), name)
			if !ok {
				w.WriteHeader(http.StatusTooManyRequests)
				return
			}
			if accepted := r.Header.Get("Accept-Encoding"); strings.Contains(accepted, "gzip") {
				r.Header.Set("Accept-Encoding", "gzip") // другие сжатия authSniffer не читает
			} else {
				r.Header.Del("Accept-Encoding")
			}
			sniffer := &authSniffer{ResponseWriter: w, attempt: attempt, public: isExtensionsPath(r.URL.Path)}
			if r.Method == http.MethodHead {
				if isMediaMethod(r.URL.Path) {
					sniffer.mediaHead = true
				} else { // у HEAD нет тела, и отказ был бы не виден
					sniffer.headOnly = true
					r = r.Clone(r.Context())
					r.Method = http.MethodGet
				}
			}
			defer sniffer.settle()
			w = sniffer
		}

		// Собственные эндпоинты poisq: Navidrome их не знает, поэтому авторизацию проверяем сами
		if srv.cast != nil && cast.IsCastPath(r.URL.Path) {
			user, ok := castAuth.check(r)
			if !ok {
				cast.WriteError(w, 40, "Wrong username or password")
				return
			}
			srv.cast.ServeHTTP(w, r.WithContext(cast.WithUser(r.Context(), user)))
			return
		}

		interceptor.ServeHTTP(w, r)
	})

	return srv
}

// setCORS разрешает браузерному клиенту с этого Origin работать с прокси (ответы и preflight).
// Без Allow-Credentials: вход идёт параметрами u/t/s или заголовком X-ND-Authorization, cookie не нужны,
// а чужой сайт не сможет читать ответы от имени браузера пользователя.
func setCORS(h http.Header, origin string) {
	h.Set("Access-Control-Allow-Origin", origin)
	h.Del("Access-Control-Allow-Credentials") // Navidrome мог прислать свой
	h.Set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS, HEAD")
	h.Set("Access-Control-Allow-Headers", "Content-Type, Authorization, X-Requested-With, X-ND-Client-Unique-Id, X-ND-Authorization")
	h.Add("Vary", "Origin")
}

// CleanHost очищает строку хоста от порта и от запятых (в случае нескольких прокси в цепочке CDN/NPM/FRP).
func CleanHost(rawHost string) string {
	if rawHost == "" {
		return ""
	}
	// Если X-Forwarded-Host содержит список через запятую (например "music.example.com, origin.example.com")
	if idx := strings.Index(rawHost, ","); idx != -1 {
		rawHost = rawHost[:idx]
	}
	return strings.TrimSpace(rawHost)
}

// ExtractClientHost определяет реальный домен клиента из X-Forwarded-Host или req.Host,
// не позволяя внешним заголовкам Origin/Referer подменять Host при прямых запросах.
func ExtractClientHost(req *http.Request) string {
	if xfh := req.Header.Get("X-Forwarded-Host"); xfh != "" {
		if cleaned := CleanHost(xfh); cleaned != "" {
			return cleaned
		}
	}
	if h := CleanHost(req.Host); h != "" {
		return h
	}
	if origin := req.Header.Get("Origin"); origin != "" {
		if u, err := url.Parse(origin); err == nil && u.Host != "" {
			return CleanHost(u.Host)
		}
	}
	if referer := req.Header.Get("Referer"); referer != "" {
		if u, err := url.Parse(referer); err == nil && u.Host != "" {
			return CleanHost(u.Host)
		}
	}
	return ""
}

// ExtractClientIP извлекает реальный IP клиента с учетом заголовков Cloudflare, Nginx и CDN.
func ExtractClientIP(req *http.Request) string {
	clientIP := req.Header.Get("CF-Connecting-IP")
	if clientIP == "" {
		clientIP = req.Header.Get("X-Real-IP")
	}
	if clientIP == "" {
		clientIP = req.RemoteAddr
		if host, _, err := net.SplitHostPort(req.RemoteAddr); err == nil {
			clientIP = host
		}
	}
	return clientIP
}

// SetupDirector настраивает функцию рерайтинга и нормализации заголовков для Reverse Proxy.
func SetupDirector(targetURL *url.URL, originalDirector func(*http.Request)) func(*http.Request) {
	return func(req *http.Request) {
		clientHost := ExtractClientHost(req)
		if clientHost == "" {
			clientHost = targetURL.Host
		}

		if originalDirector != nil {
			originalDirector(req)
		} else {
			req.URL.Scheme = targetURL.Scheme
			req.URL.Host = targetURL.Host
		}

		// Важно для CORS/CSRF и cookie в браузере при работе за CDN:
		// Host должен быть исходным хостом клиента (clientHost), а не внутренним именем контейнера
		req.Host = clientHost
		req.Header.Set("X-Forwarded-Host", clientHost)

		clientIP := ExtractClientIP(req)
		if prior := req.Header.Get("X-Forwarded-For"); prior != "" {
			req.Header.Set("X-Forwarded-For", prior+", "+clientIP)
		} else {
			req.Header.Set("X-Forwarded-For", clientIP)
		}

		// Корректная трансляция HTTPS протокола за Cloudflare и CDN
		isHTTPS := req.TLS != nil ||
			strings.EqualFold(req.Header.Get("X-Forwarded-Proto"), "https") ||
			strings.Contains(req.Header.Get("CF-Visitor"), "https")

		if isHTTPS {
			req.Header.Set("X-Forwarded-Proto", "https")
			req.Header.Set("X-Forwarded-Port", "443")
			req.Header.Set("X-Forwarded-Ssl", "on")
		} else if req.Header.Get("X-Forwarded-Proto") == "" {
			req.Header.Set("X-Forwarded-Proto", "http")
		}
	}
}

// ServeHTTP реализует интерфейс http.Handler.
func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	s.normalizeClientHeaders(r)
	if !securetransport.IsChannelRequest(r.Context()) {
		w.Header().Set("X-Content-Type-Options", "nosniff")
		limitBodyTime(w, r, s.bodyTimeout)
	}
	s.handler.ServeHTTP(w, r)
}

// defaultBodyTimeout — сколько ждём тело запроса; на длительность ответа не влияет.
const defaultBodyTimeout = 30 * time.Second

type deadlineBody struct {
	io.ReadCloser
	rc *http.ResponseController
}

func (b *deadlineBody) Read(p []byte) (int, error) {
	n, err := b.ReadCloser.Read(p)
	if err == io.EOF {
		_ = b.rc.SetReadDeadline(time.Time{})
	}
	return n, err
}

// limitBodyTime не даёт медленной отправке тела держать соединение бесконечно.
func limitBodyTime(w http.ResponseWriter, r *http.Request, timeout time.Duration) {
	if r.Body == nil || r.Body == http.NoBody || r.ContentLength == 0 || isLANIngress(r) {
		return
	}
	rc := http.NewResponseController(w)
	if rc.SetReadDeadline(time.Now().Add(timeout)) == nil {
		r.Body = &deadlineBody{r.Body, rc}
	}
}

// plainAllowed применяет политику ко всем именам запроса: Navidrome сам решает, какое из повторённых взять,
// поэтому достаточно одного запрещённого. Нечитаемый запрос и вход по ключу имени не доказывают.
// hint — признак для приложения (поле poisqSecure ошибки): secureRequired — нужен защищённый вход;
// secureAccounts — зависит от аккаунта, а имя не указано. Приложение спрашивает это до отправки токена.
func (s *Server) plainAllowed(r *http.Request) (allowed bool, hint string) {
	if all, _ := s.access.SecureOnly(); all {
		return false, secureRequired
	}
	params, names, ok := subsonicParams(r)
	if !ok || len(names) == 0 || params.Get("apiKey") != "" || params.Get("jwt") != "" {
		return s.access.PlainSubsonicAllowed(""), secureAccounts
	}
	for _, name := range names {
		if !s.access.PlainSubsonicAllowed(name) {
			return false, secureRequired
		}
	}
	return true, ""
}

const (
	secureRequired = "required"
	secureAccounts = "accounts"
)

// oversizedForm — служебный ключ params: тело длиннее предела, часть параметров не прочитана.
const oversizedForm = "\x00oversized"

// subsonicParams — параметры запроса из адреса и тела формы, как их разберёт Navidrome (ParseForm), и все имена u.
// Тело читается с ограничением и возвращается на место. ok = false, если параметры прочитаны не полностью.
func subsonicParams(r *http.Request) (params url.Values, names []string, ok bool) {
	params, err := url.ParseQuery(r.URL.RawQuery)
	ok = err == nil
	delete(params, oversizedForm)
	mediaType, _, _ := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if r.Body != nil && r.Body != http.NoBody && mediaType == "application/x-www-form-urlencoded" {
		const limit = 1 << 20
		original := r.Body
		body, err := io.ReadAll(io.LimitReader(original, limit+1))
		r.Body = &prefixedReadCloser{Reader: io.MultiReader(bytes.NewReader(body), original), Closer: original}
		form, formErr := url.ParseQuery(string(body))
		ok = ok && err == nil && formErr == nil && len(body) <= limit
		for k, v := range form {
			params[k] = append(params[k], v...)
		}
		delete(params, oversizedForm)
		if len(body) > limit {
			params.Set(oversizedForm, "1")
		}
	}
	return params, params["u"], ok
}

// writeSubsonicError отвечает ошибкой Subsonic в формате, который запросил клиент (по умолчанию XML).
func writeSubsonicError(w http.ResponseWriter, r *http.Request, code int, message, secureHint string) {
	if f := r.URL.Query().Get("f"); f == "json" || f == "jsonp" {
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		_ = json.NewEncoder(w).Encode(map[string]any{"subsonic-response": map[string]any{
			"status": "failed", "version": "1.16.1", "error": map[string]any{"code": code, "message": message, "poisqSecure": secureHint},
		}})
		return
	}
	w.Header().Set("Content-Type", "text/xml; charset=utf-8")
	var msg strings.Builder
	_ = xml.EscapeText(&msg, []byte(message))
	_, _ = io.WriteString(w, `<?xml version="1.0" encoding="UTF-8"?>`+"\n"+
		`<subsonic-response xmlns="http://subsonic.org/restapi" status="failed" version="1.16.1">`+
		`<error code="`+strconv.Itoa(code)+`" message="`+msg.String()+`"/></subsonic-response>`)
}
