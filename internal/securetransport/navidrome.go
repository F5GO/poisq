package securetransport

import (
	"context"
	"crypto/md5"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

// VerifyResult — итог проверки учётных данных в Navidrome.
type VerifyResult int

const (
	VerifyOK VerifyResult = iota
	// VerifyRejected — Navidrome ответил «неверное имя пользователя или пароль» (код 40).
	VerifyRejected
	// VerifyUnavailable — Navidrome не ответил или ответил иначе; устройства в этом случае не отзываются.
	VerifyUnavailable
)

// Verifier проверяет имя пользователя и пароль; Navidrome — единственный источник правды об аккаунтах.
type Verifier interface {
	Verify(ctx context.Context, username, password string) VerifyResult
}

// NavidromeVerifier проверяет учётные данные запросом /rest/ping с токен-авторизацией Subsonic.
type NavidromeVerifier struct {
	base   *url.URL
	client *http.Client
}

// NewNavidromeVerifier создаёт проверку для Navidrome по адресу base (внутренняя docker-сеть).
func NewNavidromeVerifier(base *url.URL, transport http.RoundTripper) *NavidromeVerifier {
	if transport == nil { // без HTTP_PROXY из окружения: токен входа не должен уйти через посторонний прокси
		direct := http.DefaultTransport.(*http.Transport).Clone()
		direct.Proxy = nil
		transport = direct
	}
	return &NavidromeVerifier{base: base, client: &http.Client{Transport: transport, Timeout: 5 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}}
}

type navidromeReply struct {
	Status string `json:"status"`
	Error  struct {
		Code int `json:"code"`
	} `json:"error"`
	User struct {
		Username     string `json:"username"`
		DownloadRole *bool  `json:"downloadRole"`
	} `json:"user"`
	Playlist struct {
		ID string `json:"id"`
	} `json:"playlist"`
}

func (v *NavidromeVerifier) Verify(ctx context.Context, username, password string) VerifyResult {
	reply, ok := v.get(ctx, username, password, "ping", nil)
	switch {
	case !ok:
		return VerifyUnavailable
	case reply.Status == "ok":
		return VerifyOK
	case reply.Status == "failed" && reply.Error.Code == 40:
		return VerifyRejected
	default:
		return VerifyUnavailable
	}
}

// CanDownload узнаёт, разрешает ли Navidrome скачивание (ND_ENABLEDOWNLOADS есть только в его настройках).
// Нет ответа или поля — ошибка: вызывающий обязан отказать.
func (v *NavidromeVerifier) CanDownload(ctx context.Context, username, password string) (bool, error) {
	reply, ok := v.get(ctx, username, password, "getUser", url.Values{"username": {username}})
	if !ok || reply.Status != "ok" || reply.User.DownloadRole == nil || !strings.EqualFold(reply.User.Username, username) {
		return false, errors.New("secure transport: library did not report the download permission")
	}
	return *reply.User.DownloadRole, nil
}

// StartScan просит Navidrome найти новые файлы. Нужен администратор.
func (v *NavidromeVerifier) StartScan(ctx context.Context, username, password string) error {
	if reply, ok := v.get(ctx, username, password, "startScan", nil); !ok || reply.Status != "ok" {
		return errors.New("secure transport: library did not start the scan")
	}
	return nil
}

// CreatePlaylist создаёт закрытый плейлист пользователя и возвращает его id.
func (v *NavidromeVerifier) CreatePlaylist(ctx context.Context, username, password, name string, songs []string) (string, error) {
	reply, ok := v.get(ctx, username, password, "createPlaylist", url.Values{"name": {name}, "songId": songs})
	if !ok || reply.Status != "ok" || reply.Playlist.ID == "" {
		return "", errors.New("secure transport: library did not create the playlist")
	}
	id := reply.Playlist.ID
	if reply, ok := v.get(ctx, username, password, "updatePlaylist", url.Values{"playlistId": {id}, "public": {"false"}}); !ok || reply.Status != "ok" {
		return id, errors.New("secure transport: library did not make the playlist private")
	}
	return id, nil
}

func (v *NavidromeVerifier) get(ctx context.Context, username, password, method string, params url.Values) (navidromeReply, bool) {
	var body struct {
		R navidromeReply `json:"subsonic-response"`
	}
	var saltBytes [8]byte
	if _, err := rand.Read(saltBytes[:]); err != nil {
		return body.R, false
	}
	salt := hex.EncodeToString(saltBytes[:])
	sum := md5.Sum([]byte(password + salt))
	u := v.base.JoinPath("rest", method)
	q := url.Values{
		"u": {username}, "t": {hex.EncodeToString(sum[:])}, "s": {salt},
		"v": {"1.16.1"}, "c": {"poisq-secure"}, "f": {"json"},
	}
	for k, values := range params {
		q[k] = values
	}
	httpMethod, form := http.MethodGet, ""
	if len(params["songId"]) > 0 { // сотни песен плейлиста не помещаются в адрес: их передаёт форма
		httpMethod, form = http.MethodPost, q.Encode()
	} else {
		u.RawQuery = q.Encode()
	}
	req, err := http.NewRequestWithContext(ctx, httpMethod, u.String(), strings.NewReader(form))
	if err != nil {
		return body.R, false
	}
	if form != "" {
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	}
	resp, err := v.client.Do(req)
	if err != nil {
		return body.R, false // ошибку не логируем: в адресе запроса токен входа
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return body.R, false
	}
	err = json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&body)
	return body.R, err == nil
}
