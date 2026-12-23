package securetransport

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"
)

const (
	// PreAuthSessionTTL — срок сессии до входа: в ней разрешён только вход.
	PreAuthSessionTTL = 2 * time.Minute
	// AuthenticatedSessionTTL — срок сессии после входа.
	AuthenticatedSessionTTL = 24 * time.Hour
	// MaxPreAuthSessions ограничивает сессии до входа: анонимный поток не занимает места вошедших.
	MaxPreAuthSessions = 1024
	// MaxSessions ограничивает сессии после входа.
	MaxSessions = 4096
	// MaxSessionsPerUser не даёт одному аккаунту занять всю таблицу; вытесняется самая старая его сессия.
	MaxSessionsPerUser = 64
	// MaxSessionsPerDevice — при превышении вытесняется самая старая сессия этого же устройства.
	MaxSessionsPerDevice = 8

	helloRatePerMinute = 20
	helloBurst         = 20
	maxRateEntries     = 4096
)

// bodyReadTimeout — сколько ждём тело запроса: иначе медленная отправка держит соединение бесконечно.
const bodyReadTimeout = 15 * time.Second

// writeStall — сколько ждём, пока клиент примет очередную порцию ответа: иначе он держал бы память и место вечно.
const writeStall = 60 * time.Second

// stallWriter продлевает срок записи на каждую порцию: длительность ответа не ограничена, простой — ограничен.
type stallWriter struct {
	http.ResponseWriter
	rc *http.ResponseController
}

func newStallWriter(w http.ResponseWriter) stallWriter {
	return stallWriter{w, http.NewResponseController(w)}
}

func (s stallWriter) Unwrap() http.ResponseWriter { return s.ResponseWriter }

func (s stallWriter) Write(p []byte) (int, error) {
	_ = s.rc.SetWriteDeadline(time.Now().Add(writeStall))
	return s.ResponseWriter.Write(p)
}

func (s stallWriter) done() {
	if f, ok := s.ResponseWriter.(http.Flusher); ok {
		f.Flush()
	}
	_ = s.rc.SetWriteDeadline(time.Time{}) // соединение используется повторно
}

// Session — подтверждённая handshake сессия канала.
type Session struct {
	id      [16]byte
	c2s     [32]byte
	s2c     [32]byte
	expires time.Time

	ip         string
	generation uint64

	mu       sync.Mutex
	window   replayWindow
	user     string // пусто до входа
	deviceID string
	password string // пароль Navidrome для запросов от имени пользователя; только в памяти
	grant    int64  // получатель раздачи; не ноль — сессия раздачи, у неё нет пользователя (shares.go)
	// unconfirmed — токен, выданный этой сессии и ещё не подтверждённый клиентом. Первый прикладной запрос
	// доказывает, что клиент его сохранил, и окончательно гасит предыдущий.
	unconfirmed *[32]byte
}

// User возвращает пользователя Navidrome сессии и пароль для запросов от его имени; ok — сессия после входа.
func (s *Session) User() (user, password string, ok bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.user, s.password, s.user != ""
}

func (s *Session) device() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.deviceID
}

// Handler обрабатывает расшифрованный запрос. Ответ, записанный в w, канал шифрует и делит на записи.
// Ошибка после начала ответа обрывает поток без последней записи, и клиент отвергает ответ как усечённый.
type Handler func(ctx context.Context, s *Session, request []byte, w io.Writer) error

// Server обслуживает PathPrefix на публичном входе Studio.
type Server struct {
	inst     *Installation
	handler  Handler
	clientIP func(*http.Request) string
	now      func() time.Time

	accounts *Accounts
	hellos   *rateLimiter
	upstream http.Handler // обработчик прокси Studio для офлайн-загрузок
	blobs    *rateLimiter

	shares        ShareService
	shareAttempts *rateLimiter
	shareManage   *rateLimiter // действия пользователей, по устройству

	mu       sync.Mutex
	sessions map[[16]byte]*Session
	swept    time.Time // последняя чистка истёкших сессий

	bodyTimeout time.Duration

	blobMu     sync.Mutex
	blobActive map[string]int // открытые выдачи файлов по устройству
	blobTotal  int
}

// NewServer создаёт обработчик протокола. clientIP возвращает адрес клиента для ограничения частоты handshake;
// ему можно доверять только после очистки заголовков от недоверенных прокси.
func NewServer(inst *Installation, handler Handler, clientIP func(*http.Request) string) *Server {
	return &Server{
		inst: inst, handler: handler, clientIP: clientIP, now: time.Now,
		sessions: make(map[[16]byte]*Session), blobActive: make(map[string]int), bodyTimeout: bodyReadTimeout, hellos: newRateLimiter(helloRatePerMinute, helloBurst, maxRateEntries),
	}
}

// SetAccounts подключает вход и устройства. Без них операции входа отвечают StatusUnavailable.
func (s *Server) SetAccounts(a *Accounts) {
	a.onRevoke = s.dropDeviceSessions
	s.accounts = a
}

func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	h := w.Header()
	h.Set("Cache-Control", "no-store")
	h.Set("X-Content-Type-Options", "nosniff")
	// Поколение читается до ключей: сессия на ключах, которые сбросили в этот момент, сразу недействительна.
	generation := s.inst.Generation()
	enabled, _, keys := s.inst.State()
	if !enabled || keys == nil {
		s.dropSessions()
		http.NotFound(w, r)
		return
	}
	switch r.URL.Path {
	case PathPrefix + "certificate":
		if r.Method != http.MethodGet {
			w.WriteHeader(http.StatusMethodNotAllowed)
			return
		}
		writeBinary(w, http.StatusOK, keys.CurrentCertificate())
	case PathPrefix + "hello":
		s.hello(w, r, keys, generation)
	case PathPrefix + "call":
		s.call(w, r)
	default:
		if token, ok := strings.CutPrefix(r.URL.Path, PathPrefix+"blob/"); ok && token != "" && !strings.Contains(token, "/") {
			s.serveBlob(w, r, token)
			return
		}
		http.NotFound(w, r)
	}
}

func writeBinary(w http.ResponseWriter, status int, body []byte) {
	w.Header().Set("Content-Type", "application/octet-stream")
	w.WriteHeader(status)
	_, _ = w.Write(body)
}

// readBody читает тело не длиннее limit; более длинное тело — ошибка.
func readBody(w http.ResponseWriter, r *http.Request, limit int, timeout time.Duration) ([]byte, int) {
	if r.Method != http.MethodPost {
		return nil, http.StatusMethodNotAllowed
	}
	rc := http.NewResponseController(w)
	_ = rc.SetReadDeadline(time.Now().Add(timeout))
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, int64(limit)))
	if err != nil {
		// Срок не снимаем: иначе сервер, дочитывая тело перед закрытием, снова ждал бы бесконечно.
		w.Header().Set("Connection", "close")
		return nil, http.StatusRequestEntityTooLarge
	}
	_ = rc.SetReadDeadline(time.Time{}) // дальше соединение живёт сколько нужно ответу
	return body, 0
}

func (s *Server) hello(w http.ResponseWriter, r *http.Request, keys *KeyStore, generation uint64) {
	body, status := readBody(w, r, helloSize, s.bodyTimeout)
	if status != 0 {
		w.WriteHeader(status)
		return
	}
	now := s.now()
	ip := s.clientIP(r)
	if !s.hellos.allow(ip, now) {
		w.WriteHeader(http.StatusTooManyRequests)
		return
	}
	if len(body) != helloSize || body[0] != wireVersion {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	epoch := binary.BigEndian.Uint32(body[1:5])
	static, ok := keys.WorkingKey(epoch, now)
	if !ok {
		// Неизвестная или истёкшая эпоха: отдаём актуальный публичный сертификат, клиент проверит его по корню.
		writeBinary(w, http.StatusConflict, keys.CurrentCertificate())
		return
	}
	sess := &Session{expires: now.Add(PreAuthSessionTTL), ip: ip, generation: generation}
	if _, err := rand.Read(sess.id[:]); err != nil {
		w.WriteHeader(http.StatusInternalServerError)
		return
	}
	payload := make([]byte, 0, helloPayloadSize)
	payload = append(payload, sess.id[:]...)
	payload = binary.BigEndian.AppendUint32(payload, uint32(PreAuthSessionTTL/time.Second))
	payload = binary.BigEndian.AppendUint32(payload, MaxRequestSize)
	payload = binary.BigEndian.AppendUint32(payload, MaxRecordSize)
	result, message2, err := respondNK(handshakePrologue(keys.InstallationID(), epoch), static, nil, body[5:], payload)
	// Первое сообщение повторяемо и не обладает прямой секретностью: сервер не принимает в нём никаких данных.
	if err != nil || len(result.payload) != 0 {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	sess.c2s, sess.s2c = result.initiatorToResponder, result.responderToInitiator
	s.addSession(sess, now)
	writeBinary(w, http.StatusOK, message2)
}

func (s *Server) call(w http.ResponseWriter, r *http.Request) {
	body, status := readBody(w, r, callHeaderSize+MaxRequestSize+noiseTagSize, s.bodyTimeout)
	if status != 0 {
		w.WriteHeader(status)
		return
	}
	if len(body) < callHeaderSize+noiseTagSize || body[0] != wireVersion {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	header := body[:callHeaderSize]
	var id [16]byte
	copy(id[:], header[1:17])
	counter := binary.BigEndian.Uint64(header[17:25])
	sess := s.session(id, s.now())
	if sess == nil {
		w.WriteHeader(http.StatusGone) // клиент выполняет новый handshake
		return
	}
	request, err := openAESGCM(deriveKey(sess.c2s, requestLabel, counter), 0, recordAAD(header, 0, true), body[callHeaderSize:])
	if err != nil {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	// Окно отмечается только после проверки подлинности: чужой мусор не может «сжечь» счётчики клиента.
	sess.mu.Lock()
	fresh := sess.window.accept(counter)
	sess.mu.Unlock()
	if !fresh {
		w.WriteHeader(http.StatusBadRequest)
		return
	}

	w.Header().Set("Content-Type", "application/octet-stream")
	w.WriteHeader(http.StatusOK)
	flush := func() {}
	if f, ok := w.(http.Flusher); ok {
		flush = f.Flush
	}
	out := newStallWriter(w)
	defer out.done()
	rw := newRecordWriter(out, flush, deriveKey(sess.s2c, responseLabel, counter), header)
	if err := s.dispatch(r.Context(), sess, request, rw); err != nil {
		return
	}
	_ = rw.Close()
}

// addSession добавляет сессию до входа. Когда места заняты, вытесняется самая старая сессия адресов, у которых их
// больше всех; адрес, который сам среди них, вытесняет свою. Новому адресу не отказываем никогда: иначе вход закрыли
// бы гости с тысячи адресов, по одному с каждого.
func (s *Server) addSession(sess *Session, now time.Time) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if now.Sub(s.swept) > time.Minute || now.Before(s.swept) { // в истёкших сессиях остаются пароли
		s.swept = now
		for id, existing := range s.sessions {
			if !now.Before(existing.expires) {
				delete(s.sessions, id)
			}
		}
	}
	guests := 0
	for _, existing := range s.sessions {
		if existing.guest() {
			guests++
		}
	}
	if guests >= MaxPreAuthSessions {
		perIP := make(map[string]int)
		for id, existing := range s.sessions {
			switch {
			case !now.Before(existing.expires):
				delete(s.sessions, id)
			case existing.guest():
				perIP[existing.ip]++
			}
		}
		guests, top := 0, 0
		for _, n := range perIP {
			guests += n
			top = max(top, n)
		}
		if guests >= MaxPreAuthSessions {
			own := perIP[sess.ip] == top
			s.evictOldest(func(x *Session) bool {
				return x.guest() && (own && x.ip == sess.ip || !own && perIP[x.ip] == top)
			})
		}
	}
	s.sessions[sess.id] = sess
}

// evictOldest удаляет самую старую из подходящих сессий. Вызывается под s.mu.
func (s *Server) evictOldest(match func(*Session) bool) {
	var oldest *Session
	for _, x := range s.sessions {
		if match(x) && (oldest == nil || x.expires.Before(oldest.expires)) {
			oldest = x
		}
	}
	if oldest != nil {
		delete(s.sessions, oldest.id)
	}
}

func (s *Server) session(id [16]byte, now time.Time) *Session {
	s.mu.Lock()
	defer s.mu.Unlock()
	sess := s.sessions[id]
	if sess != nil && (!now.Before(sess.expires) || sess.generation != s.inst.Generation()) {
		delete(s.sessions, id)
		return nil
	}
	return sess
}

func (s *Server) dropSessions() {
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(s.sessions) > 0 {
		s.sessions = make(map[[16]byte]*Session)
	}
}

// dispatch выполняет операции канала. До входа доступны только проверочный обмен, вход и продолжение по токену.
func (s *Server) dispatch(ctx context.Context, sess *Session, request []byte, w io.Writer) error {
	if len(request) == 0 {
		_, err := w.Write([]byte{StatusBadRequest})
		return err
	}
	if handled, err := s.dispatchShare(ctx, sess, request, w); handled {
		return err
	}
	switch request[0] {
	case OpPing:
		return PingHandler(ctx, sess, request, w)
	case OpTicket:
		if _, _, ok := sess.User(); !ok {
			_, err := w.Write([]byte{StatusForbidden})
			return err
		}
		if !s.confirmToken(ctx, sess) {
			return writeStatus(w, StatusUnavailable)
		}
		return s.issueTicket(ctx, sess, request[1:], w)
	case OpShareManage:
		return s.manageShares(ctx, sess, request[1:], w)
	case OpLogin, OpResume, OpSignOut:
		if s.accounts == nil {
			_, err := w.Write([]byte{StatusUnavailable})
			return err
		}
		return s.accounts.handle(ctx, s, sess, request, w)
	}
	if _, _, ok := sess.User(); !ok {
		_, err := w.Write([]byte{StatusForbidden})
		return err
	}
	if !s.confirmToken(ctx, sess) {
		return writeStatus(w, StatusUnavailable)
	}
	return s.handler(ctx, sess, request, w)
}

// authenticate привязывает сессию к устройству и продлевает её; лишние сессии устройства, аккаунта и установки
// вытесняются. Возвращает false, если сессии больше нет, она уже вошла или Secure Transport выключили.
// После привязки вызывающий проверяет, что устройство не отозвали: так отзыв либо виден проверке, либо видит сессию.
func (s *Server) authenticate(sess *Session, d Device, password string, token [32]byte, now time.Time) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.sessions[sess.id] != sess || sess.generation != s.inst.Generation() {
		return false
	}
	sess.mu.Lock()
	if sess.user != "" || sess.grant != 0 {
		sess.mu.Unlock()
		return false
	}
	sess.user, sess.deviceID, sess.password, sess.unconfirmed = d.Username, d.ID, password, &token
	sess.mu.Unlock()
	sess.expires = now.Add(AuthenticatedSessionTTL)

	limit := func(n int, match func(*Session) bool) {
		count := 0
		for _, x := range s.sessions {
			if match(x) {
				count++
			}
		}
		for ; count > n; count-- {
			s.evictOldest(func(x *Session) bool { return x != sess && match(x) })
		}
	}
	limit(MaxSessionsPerDevice, func(x *Session) bool { return x.device() == d.ID })
	limit(MaxSessionsPerUser, func(x *Session) bool { u, _, ok := x.User(); return ok && strings.EqualFold(u, d.Username) })
	limit(MaxSessions, func(x *Session) bool { return x.device() != "" })
	return true
}

// confirmToken гасит предыдущий токен устройства: запрос в сессии доказывает, что клиент сохранил новый.
func (s *Server) confirmToken(ctx context.Context, sess *Session) bool {
	sess.mu.Lock()
	token, device := sess.unconfirmed, sess.deviceID
	sess.mu.Unlock()
	if token == nil || s.accounts == nil {
		return true
	}
	if err := s.accounts.devices.Confirm(ctx, device, *token); err != nil {
		return false // база недоступна: повторим на следующем запросе
	}
	sess.mu.Lock()
	sess.unconfirmed = nil
	sess.mu.Unlock()
	return true
}

// dropDeviceSessions завершает сессии отозванных устройств.
func (s *Server) dropDeviceSessions(ids ...string) {
	if len(ids) == 0 {
		return
	}
	revoked := make(map[string]bool, len(ids))
	for _, id := range ids {
		revoked[id] = true
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for key, sess := range s.sessions {
		if revoked[sess.device()] {
			delete(s.sessions, key)
		}
	}
}
