package security

import (
	"net/http"
	"net/netip"
	"strings"
)

// localPrefixes — домашние, VPN- и служебные сети: из интернета такие адреса не приходят.
var localPrefixes = []netip.Prefix{
	netip.MustParsePrefix("127.0.0.0/8"), netip.MustParsePrefix("10.0.0.0/8"), netip.MustParsePrefix("172.16.0.0/12"),
	netip.MustParsePrefix("192.168.0.0/16"), netip.MustParsePrefix("169.254.0.0/16"), netip.MustParsePrefix("100.64.0.0/10"),
	netip.MustParsePrefix("::1/128"), netip.MustParsePrefix("fc00::/7"), netip.MustParsePrefix("fe80::/10"),
}

// clientAddrHeaders — где обратный прокси или CDN сообщает адрес клиента.
var clientAddrHeaders = []string{"X-Forwarded-For", "X-Real-IP", "CF-Connecting-IP", "True-Client-IP", "X-Client-IP", "X-Original-Forwarded-For"}

// LocalOnly — второй рубеж портов без пароля (Studio и домашний порт): если порт по ошибке пробросили наружу, запрос из
// интернета отклоняется. Проверяются адрес соединения и все адреса, которые сообщил прокси: подделать их можно только
// в сторону отказа. Чистый TCP-туннель скрывает адрес клиента, поэтому порт всё равно нельзя пробрасывать.
func LocalOnly(next http.Handler, extra []netip.Prefix) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !localRequest(r, extra) {
			http.Error(w, "this port is available only from the local network (LOCAL_NETWORKS)", http.StatusForbidden)
			return
		}
		next.ServeHTTP(w, r)
	})
}

func localRequest(r *http.Request, extra []netip.Prefix) bool {
	ap, err := netip.ParseAddrPort(r.RemoteAddr)
	if err != nil || !isLocalAddr(ap.Addr(), extra) {
		return false
	}
	for _, name := range clientAddrHeaders {
		for _, value := range r.Header.Values(name) {
			for _, part := range strings.Split(value, ",") {
				part = strings.TrimSpace(part)
				addr, err := netip.ParseAddr(strings.Trim(part, "[]"))
				if err != nil {
					ap, apErr := netip.ParseAddrPort(part)
					if apErr != nil {
						return false
					}
					addr = ap.Addr()
				}
				if !isLocalAddr(addr, extra) {
					return false
				}
			}
		}
	}
	// Forwarded (RFC 7239) и метки CDN дома не встречаются: значит, запрос пришёл через внешний прокси.
	for _, name := range []string{"Forwarded", "CF-Ray", "X-CDN-Request-ID"} {
		if r.Header.Get(name) != "" {
			return false
		}
	}
	return true
}

func isLocalAddr(addr netip.Addr, extra []netip.Prefix) bool {
	addr = addr.Unmap().WithZone("")
	for _, list := range [][]netip.Prefix{localPrefixes, extra} {
		for _, p := range list {
			if p.Contains(addr) {
				return true
			}
		}
	}
	return false
}
