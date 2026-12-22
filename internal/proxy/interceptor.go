// Package proxy реализует прозрачный HTTP Reverse Proxy для Navidrome
// с перехватом поисковых запросов и fan-out объединением результатов.
//
// Данный файл interceptor.go перехватывает запросы к эндпоинтам поиска Subsonic API (search, search2, search3),
// OpenSubsonic и нативного UI Navidrome/Feishin (/api/search, /api/song, /api/album, /api/artist)
// как для GET, так и для POST-методов, обеспечивая интеллектуальный рерайтинг и логирование.
package proxy

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"log"
	"net/http"
	"net/http/httputil"
	"net/url"
	"runtime"
	"strconv"
	"strings"
	"time"
	"unicode"

	"github.com/F5GO/poisq/internal/search"
	"github.com/F5GO/poisq/internal/securetransport"
)

// Interceptor обрабатывает входящие HTTP-запросы, определяя необходимость модификации поисковых параметров.
type Interceptor struct {
	engine       *search.Engine
	fanoutMgr    *FanoutManager
	reverseProxy *httputil.ReverseProxy
	// verify подтверждает данные входа у Navidrome до умного поиска. nil — только проверка наличия полей (тесты).
	verify func(ctx context.Context, params url.Values) bool
	// verifyNative подтверждает токен веб-интерфейса (X-ND-Authorization) перед умным поиском в /api.
	verifyNative func(req *http.Request) bool
	slots        chan struct{} // одновременных разборов запроса: каждый перебирает словарь
}

// NewInterceptor создает новый перехватчик запросов.
func NewInterceptor(engine *search.Engine, fanoutMgr *FanoutManager, reverseProxy *httputil.ReverseProxy) *Interceptor {
	return &Interceptor{
		engine:       engine,
		fanoutMgr:    fanoutMgr,
		reverseProxy: reverseProxy,
		slots:        make(chan struct{}, max(2, runtime.GOMAXPROCS(0)/2)),
	}
}

// process разбирает запрос движком, не занимая поиском все ядра. false — клиент ушёл, не дождавшись очереди.
func (it *Interceptor) process(ctx context.Context, query string) (search.SearchResult, bool) {
	select {
	case it.slots <- struct{}{}:
	case <-ctx.Done():
		return search.SearchResult{}, false
	}
	defer func() { <-it.slots }()
	return it.engine.ProcessQuery(query), true
}

// ServeHTTP анализирует путь запроса и при необходимости выполняет умную обработку.
func (it *Interceptor) ServeHTTP(w http.ResponseWriter, req *http.Request) {
	// Предварительная обработка CORS preflight запросов для браузерных клиентов
	if req.Method == http.MethodOptions {
		if origin := req.Header.Get("Origin"); origin != "" {
			setCORS(w.Header(), origin)
			w.WriteHeader(http.StatusNoContent)
			return
		}
	}

	path := strings.ToLower(req.URL.Path)

	// 1. Проверка Subsonic поиска (search3, search2, search, а также расширения .view)
	if isSubsonicSearchPath(path) {
		it.handleSubsonicSearch(w, req)
		return
	}

	// 2. Проверка Native UI / Feishin поиска (/api/search, /api/song, /api/album, /api/artist)
	if isNativeAPIPath(path) {
		it.handleNativeSearch(w, req)
		return
	}

	// getArtistInfo2 проходит в Navidrome без задержки; сохраняем только безопасный ID
	// в контексте, чтобы после upstream-ответа выполнить один локальный lookup.
	captureArtistInfoRequest(req)

	// Для объявления расширения нужен несжатый ответ, чтобы его можно было дополнить.
	if isExtensionsPath(path) {
		req.Header.Del("Accept-Encoding")
	}

	// 3. Диагностическое логирование запросов аутентификации и сессий для проверки сети и CDN
	if strings.HasPrefix(path, "/auth/") || strings.HasPrefix(path, "/api/auth") || path == "/auth" {
		clientIP := ExtractClientIP(req)
		log.Printf("[AUTH] [%s] %q (Host: %q, Origin: %q, IP: %s, Proto: %q)",
			req.Method, req.URL.Path, req.Host, req.Header.Get("Origin"), clientIP, req.Header.Get("X-Forwarded-Proto"))
	}

	it.reverseProxy.ServeHTTP(w, req)
}

func isSubsonicSearchPath(path string) bool {
	return strings.Contains(path, "/rest/search3") ||
		strings.Contains(path, "/rest/search2") ||
		strings.Contains(path, "/rest/search")
}

func isNativeAPIPath(path string) bool {
	return strings.Contains(path, "/api/search") ||
		strings.HasPrefix(path, "/api/song") ||
		strings.HasPrefix(path, "/api/album") ||
		strings.HasPrefix(path, "/api/artist")
}

func (it *Interceptor) handleSubsonicSearch(w http.ResponseWriter, req *http.Request) {
	start := time.Now()
	q := req.URL.Query()

	// Ищем поисковый запрос в параметрах query, q, any
	paramName := "query"
	rawQuery := q.Get("query")
	if rawQuery == "" {
		if q.Get("q") != "" {
			paramName = "q"
			rawQuery = q.Get("q")
		} else if q.Get("any") != "" {
			paramName = "any"
			rawQuery = q.Get("any")
		}
	}

	// Поддержка POST-запросов со строкой поиска в теле (application/x-www-form-urlencoded)
	var isFormBody bool
	var formBytes []byte
	var parsedForm url.Values
	// Тело читаем и тогда, когда запрос в адресе: вход (u, t, s) и клиент (c) могут лежать в теле.
	if req.Method == http.MethodPost && req.Body != nil {
		contentType := req.Header.Get("Content-Type")
		if strings.Contains(strings.ToLower(contentType), "application/x-www-form-urlencoded") {
			origBody := req.Body
			body, err := io.ReadAll(io.LimitReader(origBody, 1024*1024+1))
			_ = origBody.Close()
			if err == nil && len(body) <= 1024*1024 {
				if form, parseErr := url.ParseQuery(string(body)); parseErr == nil {
					parsedForm = form
					if rawQuery == "" {
						if v := form.Get("query"); v != "" {
							paramName = "query"
							rawQuery = v
							isFormBody = true
						} else if v := form.Get("q"); v != "" {
							paramName = "q"
							rawQuery = v
							isFormBody = true
						} else if v := form.Get("any"); v != "" {
							paramName = "any"
							rawQuery = v
							isFormBody = true
						}
					}
				}
				formBytes = body
				req.Body = io.NopCloser(bytes.NewReader(body))
			} else if err == nil {
				// Если тело превысило 1 МБ, восстанавливаем уже прочитанный префикс и отдаем как есть.
				req.Body = io.NopCloser(bytes.NewReader(body[:1024*1024]))
			}
		}
	}

	// Умный поиск — только для запросов с данными входа и разумной длины: иначе аноним расходовал бы процессор и
	// память (кеш запросов) без обращения к Navidrome. jsonp отдаёт сам Navidrome: слияние не знает этого формата.
	authorized := q.Get("u") != "" || q.Get("apiKey") != "" || parsedForm.Get("u") != "" || parsedForm.Get("apiKey") != "" ||
		req.Header.Get("X-ND-Authorization") != "" || req.Header.Get("Authorization") != ""
	if strings.TrimSpace(rawQuery) == "" || !smartQuery(rawQuery) || !authorized || q.Get("f") == "jsonp" || parsedForm.Get("f") == "jsonp" {
		it.reverseProxy.ServeHTTP(w, req)
		return
	}

	// Нечёткий поиск дорог, поэтому до него Navidrome подтверждает вход (результат кешируется). Запросы из защищённого
	// канала уже прошли вход в канале, а домашний порт доступен только локальной сети.
	if it.verify != nil && !securetransport.IsChannelRequest(req.Context()) && !isLANIngress(req) {
		params := url.Values{}
		for _, k := range append(append([]string(nil), authParams...), "v", "c") {
			if v := q.Get(k); v != "" {
				params.Set(k, v)
			} else if v := parsedForm.Get(k); v != "" {
				params.Set(k, v)
			}
		}
		if !it.verify(req.Context(), params) {
			it.reverseProxy.ServeHTTP(w, req)
			return
		}
	}

	clientIP := ExtractClientIP(req)

	res, ok := it.process(req.Context(), rawQuery)
	if !ok {
		return
	}
	elapsedMs := float64(time.Since(start).Microseconds()) / 1000.0
	logSearch(req, "[REWRITE] [%s] %s=%q -> %q [%.2fms] (Agent: %q, IP: %s, Path: %s)",
		req.Method, paramName, rawQuery, res.RewrittenQuery, elapsedMs, req.UserAgent(), clientIP, req.URL.Path)

	// Переносим параметры из тела POST-запроса (включая c=poisq и авторизацию) в query до проверки NeedsDecoratedTitles и fan-out.
	if parsedForm != nil {
		merged := req.URL.Query()
		for k, v := range parsedForm {
			if merged.Get(k) == "" {
				merged[k] = v
			}
		}
		req.URL.RawQuery = merged.Encode()
	}

	// Формируем расширенный список запросов для широкого и точного параллельного поиска
	queries := search.ExpandQuery(rawQuery, &res)

	// Хвост «(запрос)» нужен клиентам с локальной фильтрацией выдачи; нашему приложению он не нужен.
	decorateTitles := rawQuery != "" && (res.RewrittenQuery != rawQuery || len(queries) > 1 || res.NeedsFanout) && NeedsDecoratedTitles(req)

	if len(queries) > 1 || res.RewrittenQuery != rawQuery || res.NeedsFanout {
		it.fanoutMgr.ExecuteMultiFanout(w, req, queries, paramName, rawQuery, decorateTitles)
		return
	}

	// Одиночный рерайт: обновляем поисковый параметр в нижнем регистре с сохранением остальных параметров
	navidromeQuery := strings.ToLower(res.RewrittenQuery)
	if isFormBody {
		parsedForm, _ := url.ParseQuery(string(formBytes))
		parsedForm.Set(paramName, navidromeQuery)
		newBody := parsedForm.Encode()
		req.Body = io.NopCloser(strings.NewReader(newBody))
		req.ContentLength = int64(len(newBody))
		req.Header.Set("Content-Length", strconv.Itoa(len(newBody)))
	} else {
		q.Set(paramName, navidromeQuery)
		req.URL.RawQuery = q.Encode()
		req.RequestURI = req.URL.RequestURI()
	}

	it.reverseProxy.ServeHTTP(w, req)
}

func (it *Interceptor) handleNativeSearch(w http.ResponseWriter, req *http.Request) {
	q := req.URL.Query()

	// Ищем параметры фильтрации native UI: "title", "name", "_search" или "query" / "q",
	// а также JSON-объект filter={"q":"..."} или filter={"_search":"..."}, используемый react-admin
	var isFilterJSON bool
	var filterMap map[string]interface{}
	var filterKey string
	var filterVal string

	targetParam := ""
	if q.Get("title") != "" {
		targetParam = "title"
	} else if q.Get("name") != "" {
		targetParam = "name"
	} else if q.Get("_search") != "" {
		targetParam = "_search"
	} else if q.Get("query") != "" {
		targetParam = "query"
	} else if q.Get("q") != "" {
		targetParam = "q"
	} else if f := q.Get("filter"); f != "" {
		if err := json.Unmarshal([]byte(f), &filterMap); err == nil {
			for _, k := range []string{"_search", "q", "title", "name", "query"} {
				if v, ok := filterMap[k].(string); ok && strings.TrimSpace(v) != "" {
					isFilterJSON = true
					filterKey = k
					filterVal = v
					targetParam = "filter." + k
					break
				}
			}
		}
	}

	// Веб-интерфейс Navidrome всегда шлёт свой токен; без него умный поиск не запускаем.
	// Токен подтверждает Navidrome: иначе хватило бы любого заголовка. verifyNative nil — только в тестах.
	hasToken := req.Header.Get("X-ND-Authorization") != ""
	if targetParam == "" || (!hasToken && !isLANIngress(req)) || !smartQuery(filterVal) || !smartQuery(q.Get(targetParam)) ||
		(!isLANIngress(req) && it.verifyNative != nil && !it.verifyNative(req)) {
		it.reverseProxy.ServeHTTP(w, req)
		return
	}

	clientIP := ExtractClientIP(req)

	start := time.Now()
	val := filterVal
	if !isFilterJSON {
		val = q.Get(targetParam)
	}
	res, ok := it.process(req.Context(), val)
	if !ok {
		return
	}
	elapsedMs := float64(time.Since(start).Microseconds()) / 1000.0
	log.Printf("[REWRITE-NATIVE] [%s] %s=%q -> %q [%.2fms] (Agent: %q, IP: %s, Path: %s)",
		req.Method, targetParam, val, res.RewrittenQuery, elapsedMs, req.UserAgent(), clientIP, req.URL.Path)

	normalizedQuery := lowerNonASCII(res.RewrittenQuery)
	if isFilterJSON {
		filterMap[filterKey] = normalizedQuery
		if newFilterBytes, err := json.Marshal(filterMap); err == nil {
			q.Set("filter", string(newFilterBytes))
		}
	} else {
		q.Set(targetParam, normalizedQuery)
	}
	req.URL.RawQuery = q.Encode()
	req.RequestURI = req.URL.RequestURI()

	it.reverseProxy.ServeHTTP(w, req)
}

const maxSmartQuery = 512 // байт

func smartQuery(q string) bool { return len(q) <= maxSmartQuery }

// logSearch пишет запрос поиска в журнал; содержимое запросов из защищённого канала в журнал не попадает.
func logSearch(req *http.Request, format string, args ...any) {
	if !securetransport.IsChannelRequest(req.Context()) {
		log.Printf(format, args...)
	}
}

// lowerNonASCII приводит к нижнему регистру только не-ASCII руны (для регистрозависимого SQLite LIKE на кириллице),
// сохраняя регистр латиницы для обратной совместимости с нативным UI и тестами.
func lowerNonASCII(s string) string {
	var b strings.Builder
	b.Grow(len(s))
	changed := false
	for _, r := range s {
		if r > unicode.MaxASCII {
			lr := unicode.ToLower(r)
			if lr != r {
				changed = true
			}
			b.WriteRune(lr)
		} else {
			b.WriteRune(r)
		}
	}
	if !changed {
		return s
	}
	return b.String()
}
