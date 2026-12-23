package securetransport

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/ed25519"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net/http"
	"sync/atomic"
	"time"
)

var (
	// ErrSessionGone — сессия закончилась: нужен новый Dial.
	ErrSessionGone = errors.New("secure transport: session is gone")
	// ErrServerIdentity — по адресу отвечает не та установка или её ключ подменён.
	ErrServerIdentity = errors.New("secure transport: server identity mismatch")
)

// HTTPStatusError — сервер или прокси перед ним ответил не по протоколу.
type HTTPStatusError int

func (e HTTPStatusError) Error() string {
	return fmt.Sprintf("secure transport: HTTP status %d", int(e))
}

// Client — сторона инициатора канала на Go: так одна Studio обращается к другой. Методы безопасны для одновременных вызовов.
type Client struct {
	http     *http.Client
	base     string
	id       [16]byte
	c2s, s2c [32]byte
	counter  atomic.Uint64
}

// Dial открывает сессию с установкой installationID, чей корневой ключ root известен заранее. Правила соединения
// (какие адреса разрешены) задаёт transport; переадресация запрещена всегда.
func Dial(ctx context.Context, transport http.RoundTripper, origin string, installationID [16]byte, root ed25519.PublicKey) (*Client, error) {
	c := &Client{base: origin + PathPrefix, http: &http.Client{Transport: transport,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}}
	status, cert, err := c.do(ctx, http.MethodGet, "certificate", nil, CertificateSize)
	if err != nil {
		return nil, err
	}
	if status != http.StatusOK {
		return nil, HTTPStatusError(status)
	}
	// Сертификат мог закэшировать прокси: на 409 сервер присылает действующий, пробуем с ним один раз.
	for attempt := 0; ; attempt++ {
		status, body, err := c.hello(ctx, cert, installationID, root)
		if err != nil {
			return nil, err
		}
		if status == http.StatusOK {
			return c, nil
		}
		if status != http.StatusConflict || attempt > 0 {
			return nil, HTTPStatusError(status)
		}
		cert = body
	}
}

func (c *Client) hello(ctx context.Context, rawCert []byte, installationID [16]byte, root ed25519.PublicKey) (int, []byte, error) {
	cert, err := ParseWorkingCertificate(rawCert, root, installationID)
	if err != nil {
		return 0, nil, ErrServerIdentity
	}
	if !cert.ValidAt(time.Now()) {
		return 0, nil, fmt.Errorf("%w: certificate is out of date", ErrServerIdentity)
	}
	static, err := ecdh.X25519().NewPublicKey(cert.WorkingKey[:])
	if err != nil {
		return 0, nil, ErrServerIdentity
	}
	initiator, message1, err := newNKInitiator(handshakePrologue(installationID, cert.Epoch), static, nil, nil)
	if err != nil {
		return 0, nil, err
	}
	body := append(binary.BigEndian.AppendUint32([]byte{wireVersion}, cert.Epoch), message1...)
	status, reply, err := c.do(ctx, http.MethodPost, "hello", body, 1024)
	if err != nil || status != http.StatusOK {
		return status, reply, err
	}
	result, err := initiator.readMessage2(reply)
	if err != nil || len(result.payload) != helloPayloadSize {
		return 0, nil, ErrServerIdentity
	}
	copy(c.id[:], result.payload[:16])
	c.c2s, c.s2c = result.initiatorToResponder, result.responderToInitiator
	return status, nil, nil
}

// Call выполняет один запрос. Ответ длиннее limit, усечённый или изменённый — ошибка.
func (c *Client) Call(ctx context.Context, request []byte, limit int) ([]byte, error) {
	if len(request) == 0 || len(request) > MaxRequestSize {
		return nil, errors.New("secure transport: invalid request size")
	}
	counter := c.counter.Add(1)
	header := callHeader(c.id, counter)
	sealed, err := sealAESGCM(deriveKey(c.c2s, requestLabel, counter), 0, recordAAD(header, 0, true), request)
	if err != nil {
		return nil, err
	}
	resp, err := c.send(ctx, http.MethodPost, "call", append(append([]byte(nil), header...), sealed...))
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	switch resp.StatusCode {
	case http.StatusOK:
		return readRecords(resp.Body, deriveKey(c.s2c, responseLabel, counter), header, limit)
	case http.StatusGone:
		return nil, ErrSessionGone
	default:
		return nil, HTTPStatusError(resp.StatusCode)
	}
}

func (c *Client) send(ctx context.Context, method, path string, body []byte) (*http.Response, error) {
	req, err := http.NewRequestWithContext(ctx, method, c.base+path, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/octet-stream")
	req.Header.Set("User-Agent", "poisq")
	return c.http.Do(req)
}

func (c *Client) do(ctx context.Context, method, path string, body []byte, limit int64) (int, []byte, error) {
	resp, err := c.send(ctx, method, path, body)
	if err != nil {
		return 0, nil, err
	}
	defer resp.Body.Close()
	out, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	if err != nil {
		return 0, nil, err
	}
	if int64(len(out)) > limit && (resp.StatusCode == http.StatusOK || resp.StatusCode == http.StatusConflict) {
		return 0, nil, ErrServerIdentity // по адресу отвечает что-то постороннее, например страница входа прокси
	}
	return resp.StatusCode, out, nil
}
