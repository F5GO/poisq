package sharing

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"

	"github.com/F5GO/poisq/internal/securetransport"
)

// Ответы отправителя, на которые получатель реагирует по-разному.
var (
	// ErrUnavailable — раздачи больше нет: повторять бесполезно.
	ErrUnavailable = errors.New("sharing: share is unavailable")
	// ErrItemUnavailable — недоступен только этот файл.
	ErrItemUnavailable = errors.New("sharing: file is unavailable")
	// ErrChanged — файл изменился: начать его заново.
	ErrChanged = errors.New("sharing: file has changed")
	// ErrRetry — повторить позже.
	ErrRetry = errors.New("sharing: try again later")
)

const maxPreviewReply = 1 << 20

// Remote — чужая раздача глазами получателя.
type Remote struct {
	invite Invite
	client *securetransport.Client
}

// DialRemote открывает канал с установкой из приглашения. В продукте transport — httpclient.PublicOnlyTransport:
// иначе приглашение заставило бы сервер обращаться в домашнюю сеть.
func DialRemote(ctx context.Context, transport http.RoundTripper, inv Invite) (*Remote, error) {
	c, err := securetransport.Dial(ctx, transport, inv.Origin, inv.Installation, inv.RootKey())
	if err != nil {
		return nil, err
	}
	return &Remote{invite: inv, client: c}, nil
}

func (r *Remote) call(ctx context.Context, op byte, body []byte, limit int) ([]byte, error) {
	reply, err := r.client.Call(ctx, append([]byte{op}, body...), limit+1)
	if err != nil {
		return nil, err
	}
	if len(reply) == 0 {
		return nil, errors.New("sharing: empty reply")
	}
	switch reply[0] {
	case securetransport.StatusOK:
		return reply[1:], nil
	case securetransport.StatusShareUnavailable:
		return nil, ErrUnavailable
	case securetransport.StatusForbidden:
		return nil, ErrItemUnavailable
	case securetransport.StatusShareChanged:
		return nil, ErrChanged
	case securetransport.StatusRateLimited, securetransport.StatusUnavailable:
		return nil, ErrRetry
	default:
		return nil, fmt.Errorf("sharing: unexpected status %#x", reply[0])
	}
}

// Preview читает весь список. Заявленное количество сверяется с полученным.
func (r *Remote) Preview(ctx context.Context) (Preview, error) {
	var out Preview
	for page := 0; page*previewPage < MaxItems; page++ {
		body := append(append([]byte(nil), r.invite.Share[:]...), r.invite.Secret[:]...)
		raw, err := r.call(ctx, securetransport.OpSharePreview, binary.BigEndian.AppendUint16(body, uint16(page)), maxPreviewReply)
		if err != nil {
			return Preview{}, err
		}
		var p Preview
		if err := json.Unmarshal(raw, &p); err != nil {
			return Preview{}, err
		}
		if p.Count < 1 || p.Count > MaxItems || page > 0 && p.Count != out.Count {
			return Preview{}, errors.New("sharing: inconsistent preview")
		}
		items := append(out.Items, p.Items...)
		out = p
		out.Items = items
		if len(items) >= p.Count || len(p.Items) == 0 {
			break
		}
	}
	if len(out.Items) != out.Count {
		return Preview{}, errors.New("sharing: inconsistent preview")
	}
	return out, nil
}

// Claim запрашивает доступ для ключа key или узнаёт состояние прежнего запроса.
func (r *Remote) Claim(ctx context.Context, key [32]byte, name string) (byte, error) {
	name = clean(name, maxPeerName)
	body := append(append(append([]byte(nil), r.invite.Share[:]...), r.invite.Secret[:]...), key[:]...)
	body = append(append(body, byte(len(name))), name...)
	reply, err := r.call(ctx, securetransport.OpShareClaim, body, 1)
	if err != nil {
		return 0, err
	}
	if len(reply) != 1 || reply[0] > ClaimDenied {
		return 0, errors.New("sharing: malformed claim reply")
	}
	return reply[0], nil
}

// Resume привязывает сессию к раздаче: дальше доступны Read, Digest и Done.
func (r *Remote) Resume(ctx context.Context, key [32]byte) error {
	_, err := r.call(ctx, securetransport.OpShareResume, append(append([]byte(nil), r.invite.Share[:]...), key[:]...), 4)
	return err
}

// Chunk — кусок файла. Все куски одного файла обязаны иметь одну Version.
type Chunk struct {
	Version [16]byte
	Size    int64
	Data    []byte
}

// Read читает до length байт файла index с места offset; нулевая version — любая текущая.
func (r *Remote) Read(ctx context.Context, index uint32, kind byte, version [16]byte, offset int64, length int) (Chunk, error) {
	body := append(binary.BigEndian.AppendUint32(nil, index), kind)
	body = append(body, version[:]...)
	body = binary.BigEndian.AppendUint64(body, uint64(offset))
	body = binary.BigEndian.AppendUint32(body, uint32(length))
	reply, err := r.call(ctx, securetransport.OpShareRead, body, 24+length)
	if err != nil {
		return Chunk{}, err
	}
	if len(reply) < 24 {
		return Chunk{}, errors.New("sharing: malformed read reply")
	}
	c := Chunk{Version: [16]byte(reply), Size: int64(binary.BigEndian.Uint64(reply[16:])), Data: reply[24:]}
	if c.Size < 0 || c.Size > MaxFileSize || int64(len(c.Data)) != min(int64(length), c.Size-offset) {
		return Chunk{}, errors.New("sharing: malformed read reply")
	}
	return c, nil
}

// Digest возвращает SHA-256 файла и версию, к которой он относится.
func (r *Remote) Digest(ctx context.Context, index uint32, kind byte, version [16]byte) (sum [32]byte, size int64, err error) {
	reply, err := r.call(ctx, securetransport.OpShareDigest, append(append(binary.BigEndian.AppendUint32(nil, index), kind), version[:]...), 56)
	if err != nil {
		return sum, 0, err
	}
	if len(reply) != 56 || version != [16]byte{} && [16]byte(reply) != version {
		return sum, 0, errors.New("sharing: malformed digest reply")
	}
	return [32]byte(reply[24:]), int64(binary.BigEndian.Uint64(reply[16:])), nil
}

// Done сообщает, что всё получено: ключ получателя перестаёт действовать.
func (r *Remote) Done(ctx context.Context) error {
	_, err := r.call(ctx, securetransport.OpShareDone, nil, 0)
	return err
}
