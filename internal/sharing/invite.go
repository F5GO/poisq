package sharing

import (
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"strings"

	"github.com/F5GO/poisq/internal/securetransport"
)

// Приглашение: version u8 · установка [16] · корневой ключ [32] · раздача [16] · вид u8 · S [32] · адрес.
// Вид, срок и необходимость подтверждения сервер берёт из своей базы: получатель не может их изменить.
const (
	invitePrefix  = "poisq://share#"
	inviteVersion = 1
	inviteFixed   = 1 + 16 + 32 + 16 + 1 + 32
	maxInvite     = 512

	emojiLabel = "poisq-share/v1 emoji"
)

// ErrInvite — текст не является приглашением poisq.
var ErrInvite = errors.New("sharing: invalid invite")

// Invite — разобранное приглашение.
type Invite struct {
	Installation [16]byte
	Root         [32]byte
	Share        [16]byte
	QR           bool
	Secret       [32]byte
	Origin       string
}

func (i Invite) String() string {
	b := append([]byte{inviteVersion}, i.Installation[:]...)
	b = append(b, i.Root[:]...)
	b = append(b, i.Share[:]...)
	kind := byte(0)
	if i.QR {
		kind = 1
	}
	b = append(b, kind)
	b = append(b, i.Secret[:]...)
	return invitePrefix + base64.RawURLEncoding.EncodeToString(append(b, i.Origin...))
}

// ParseInvite находит приглашение внутри вставленного текста.
func ParseInvite(text string) (Invite, error) {
	_, rest, ok := strings.Cut(text, invitePrefix)
	if !ok {
		return Invite{}, ErrInvite
	}
	if end := strings.IndexFunc(rest, func(r rune) bool {
		return !(r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '-' || r == '_')
	}); end >= 0 {
		rest = rest[:end]
	}
	if len(rest) > maxInvite {
		return Invite{}, ErrInvite
	}
	b, err := base64.RawURLEncoding.Strict().DecodeString(rest)
	if err != nil || len(b) <= inviteFixed || b[0] != inviteVersion || b[65] > 1 {
		return Invite{}, ErrInvite
	}
	i := Invite{QR: b[65] == 1, Origin: string(b[inviteFixed:])}
	copy(i.Installation[:], b[1:])
	copy(i.Root[:], b[17:])
	copy(i.Share[:], b[49:])
	copy(i.Secret[:], b[66:])
	if canonical, err := securetransport.CanonicalOrigin(i.Origin); err != nil || canonical != i.Origin {
		return Invite{}, ErrInvite
	}
	return i, nil
}

// RootKey — корневой ключ установки отправителя.
func (i Invite) RootKey() ed25519.PublicKey { return i.Root[:] }

// Emoji — 4 эмодзи, по которым люди убеждаются, что запрос пришёл именно от нужного человека.
func Emoji(share [16]byte, key [32]byte) string {
	b := append([]byte(emojiLabel), share[:]...)
	return strings.Join(securetransport.DigestEmoji(sha256.Sum256(append(b, key[:]...))), " ")
}
