package httpclient

import (
	"fmt"
	"net"
	"net/http"
	"net/netip"
	"syscall"
	"time"
)

// Служебные диапазоны, которых нет среди проверок net.IP: общий NAT провайдера, документация, резерв,
// а также IPv6-адреса, внутри которых спрятан IPv4 (NAT64, 6to4, Teredo).
// Диапазон для испытаний сетей (RFC 2544) разрешён намеренно: адреса из него подставляют всем сайтам VPN-клиенты с режимом fake-ip.
var reservedNets = func() []netip.Prefix {
	var out []netip.Prefix
	for _, s := range []string{
		"0.0.0.0/8", "100.64.0.0/10", "192.0.0.0/24", "192.0.2.0/24", "198.51.100.0/24",
		"203.0.113.0/24", "240.0.0.0/4", "64:ff9b::/96", "64:ff9b:1::/48", "100::/64", "2001::/32", "2001:db8::/32", "2002::/16",
	} {
		out = append(out, netip.MustParsePrefix(s))
	}
	return out
}()

// IsPublicIP сообщает, что адрес внешний: не домашний, не локальный и не служебный.
func IsPublicIP(ip net.IP) bool {
	addr, ok := netip.AddrFromSlice(ip)
	if !ok {
		return false
	}
	addr = addr.Unmap()
	if !addr.IsGlobalUnicast() || addr.IsPrivate() {
		return false
	}
	for _, p := range reservedNets {
		if p.Contains(addr) {
			return false
		}
	}
	return true
}

// PublicOnlyTransport соединяется только с внешними адресами. Адрес проверяется в момент соединения: имя, ведущее
// на внутренний IP, проверка URL не видит. HTTP-прокси из окружения не используется: он соединялся бы сам.
func PublicOnlyTransport() *http.Transport {
	t := http.DefaultTransport.(*http.Transport).Clone()
	t.Proxy = nil
	t.DialContext = (&net.Dialer{Timeout: 10 * time.Second, KeepAlive: 30 * time.Second,
		Control: func(_, address string, _ syscall.RawConn) error {
			host, _, err := net.SplitHostPort(address)
			if err != nil {
				return err
			}
			if !IsPublicIP(net.ParseIP(host)) {
				return fmt.Errorf("запрещён запрос к локальному или служебному адресу: %s", host)
			}
			return nil
		}}).DialContext
	return t
}
