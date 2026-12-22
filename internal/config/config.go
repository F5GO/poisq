// Package config отвечает за загрузку, валидацию и предоставление параметров
// конфигурации сервиса poisq из переменных окружения.
// Код обеспечивает централизованное управление настройками и значениями по умолчанию.
package config

import (
	"fmt"
	"log"
	"net/netip"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"
)

// Version определяет текущую версию микросервиса poisq.
const Version = "0.0.1"

// Config содержит все настраиваемые параметры микросервиса poisq.
type Config struct {
	// ListenAddr — публичный адрес и порт Subsonic-прокси (только умный поиск, по умолчанию ":4534").
	ListenAddr string

	// LANListenAddr — домашний порт Subsonic-прокси без шифрования (пусто — выключен). FRP его не пробрасывает:
	// на нём не действуют фильтр веб-интерфейса Navidrome и политика «только защищённый вход».
	LANListenAddr string

	// AdminListenAddr — внутренний адрес и порт панели управления и AI-комбайна (по умолчанию ":4535").
	AdminListenAddr string

	// NavidromeURL — URL вышестоящего инстанса Navidrome (по умолчанию "http://navidrome:4533").
	NavidromeURL *url.URL

	// NavidromeDBPath — путь к файлу SQLite базы данных Navidrome (по умолчанию "/data/navidrome.db").
	NavidromeDBPath string

	// PoisqDBPath — путь к собственной SQLite базе данных poisq.db (по умолчанию "/data/poisq.db").
	PoisqDBPath string

	// MusicPath — корневая директория медиатеки с правами на чтение и запись (по умолчанию "/music").
	MusicPath string

	// SecretKey — мастер-ключ для шифрования API-ключей в БД (AES-256-GCM).
	SecretKey string

	// SyncInterval — интервал периодической синхронизации словаря и обогащения SQLite (по умолчанию 2m).
	SyncInterval time.Duration

	// TrustedProxies — адреса обратных прокси (nginx, frpc, cloudflared), которым верим в заголовках X-Forwarded-*, CF-* и Remote-User.
	TrustedProxies []netip.Prefix

	// LocalNetworks — дополнительные сети, которым доступны Studio и домашний порт (кроме частных и VPN).
	LocalNetworks []netip.Prefix

	// ClientIPHeader — единственный заголовок с адресом клиента, который перезаписывает обратный прокси.
	ClientIPHeader string

	// LogLevel — уровень логирования ("debug", "info", "warn").
	LogLevel string

	// AliasesFile — локальный путь к файлу aliases.json (по умолчанию "/data/aliases.json").
	AliasesFile string

	// AliasesSyncURL — URL удаленного файла aliases.json на GitHub для ежедневного автообновления.
	AliasesSyncURL string

	// EnableDebugAPI — флаг включения диагностических эндпоинтов /_smart/* (по умолчанию false для безопасности).
	EnableDebugAPI bool

	// AlignerURL — адрес сервиса акустического выравнивания poisq-aligner (например, "http://aligner:4540").
	// Пусто — сервис не используется, караоке-тайминг строится облачным режимом Groq Whisper + Gemini.
	AlignerURL string

	// AlignerToken — необязательный токен доступа к сервису выравнивания (заголовок Authorization: Bearer).
	AlignerToken string

	// AlignerMusicPath — путь к медиатеке внутри контейнера выравнивания, если он отличается от MUSIC_PATH.
	AlignerMusicPath string

	// BiographyFirstRequestWait limits how long a Subsonic request waits for
	// an accepted detached biography job before returning the upstream result.
	BiographyFirstRequestWait time.Duration

	// BiographyDailyLimit — сколько биографий в сутки можно заказать просмотром артиста (0 — только из Studio).
	BiographyDailyLimit int
}

// Load считывает конфигурацию из переменных окружения или устанавливает значения по умолчанию.
func Load() (*Config, error) {
	listenAddr := getEnv("LISTEN_ADDR", ":4534")
	adminListenAddr := getEnv("ADMIN_LISTEN_ADDR", ":4535")
	lanListenAddr := strings.TrimSpace(os.Getenv("LAN_LISTEN_ADDR"))
	rawNavidromeURL := getEnv("NAVIDROME_URL", "http://navidrome:4533")
	dbPath := getEnv("NAVIDROME_DB_PATH", "/data/navidrome.db")
	poisqDBPath := getEnv("POISQ_DB_PATH", "/data/poisq.db")
	musicPath := getEnv("MUSIC_PATH", "/music")
	secretKey := getEnv("POISQ_SECRET_KEY", "")
	rawSyncInterval := getEnv("SYNC_INTERVAL", "2m")
	rawTrusted := getEnv("TRUSTED_PROXIES", "127.0.0.0/8,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,fc00::/7")
	logLevel := strings.ToLower(getEnv("LOG_LEVEL", "info"))
	aliasesFile := getEnv("ALIASES_FILE", "/data/aliases.json")
	aliasesSyncURL := getEnv("ALIASES_SYNC_URL", "https://raw.githubusercontent.com/F5GO/poisq/main/aliases.json")
	rawDebugAPI := getEnv("ENABLE_DEBUG_API", "false")
	rawBiographyWait := getEnv("BIO_FIRST_REQUEST_WAIT", "25s")

	parsedURL, err := url.Parse(rawNavidromeURL)
	if err != nil || (parsedURL.Scheme != "http" && parsedURL.Scheme != "https") || parsedURL.Host == "" {
		return nil, fmt.Errorf("некорректный NAVIDROME_URL %q: ожидается http:// или https:// URL с хостом", rawNavidromeURL)
	}

	syncInterval, err := time.ParseDuration(rawSyncInterval)
	if err != nil || syncInterval <= 0 {
		log.Printf("[WARN] Некорректный SYNC_INTERVAL %q, используется 2m: %v", rawSyncInterval, err)
		syncInterval = 2 * time.Minute
	}

	trustedProxies, err := parsePrefixes(rawTrusted)
	if err != nil {
		return nil, fmt.Errorf("некорректный TRUSTED_PROXIES %q: %w", rawTrusted, err)
	}

	localNetworks, err := parsePrefixes(os.Getenv("LOCAL_NETWORKS"))
	if err != nil {
		return nil, fmt.Errorf("некорректный LOCAL_NETWORKS: %w", err)
	}

	enableDebugAPI, err := strconv.ParseBool(rawDebugAPI)
	if err != nil {
		enableDebugAPI = false
	}
	biographyWait, err := time.ParseDuration(rawBiographyWait)
	if err != nil || biographyWait < 5*time.Second || biographyWait > 30*time.Second {
		log.Printf("[WARN] Некорректный BIO_FIRST_REQUEST_WAIT %q, используется 25s", rawBiographyWait)
		biographyWait = 25 * time.Second
	}

	biographyDaily, err := strconv.Atoi(strings.TrimSpace(getEnv("BIO_DAILY_LIMIT", "200")))
	if err != nil || biographyDaily < 0 {
		log.Printf("[WARN] Некорректный BIO_DAILY_LIMIT, используется 200")
		biographyDaily = 200
	}

	cfg := &Config{
		ListenAddr:                listenAddr,
		AdminListenAddr:           adminListenAddr,
		LANListenAddr:             lanListenAddr,
		NavidromeURL:              parsedURL,
		NavidromeDBPath:           dbPath,
		PoisqDBPath:               poisqDBPath,
		MusicPath:                 musicPath,
		SecretKey:                 secretKey,
		SyncInterval:              syncInterval,
		TrustedProxies:            trustedProxies,
		LocalNetworks:             localNetworks,
		ClientIPHeader:            getEnv("CLIENT_IP_HEADER", "X-Real-IP"),
		LogLevel:                  logLevel,
		AliasesFile:               aliasesFile,
		AliasesSyncURL:            aliasesSyncURL,
		EnableDebugAPI:            enableDebugAPI,
		AlignerURL:                strings.TrimSpace(getEnv("ALIGNER_URL", "")),
		AlignerToken:              getEnv("ALIGNER_TOKEN", ""),
		AlignerMusicPath:          strings.TrimSpace(getEnv("ALIGNER_MUSIC_PATH", "")),
		BiographyFirstRequestWait: biographyWait,
		BiographyDailyLimit:       biographyDaily,
	}

	return cfg, nil
}

// getEnv возвращает значение переменной окружения или defaultValue, если она не установлена.
// parsePrefixes разбирает список подсетей и одиночных адресов через запятую; "none" — не доверять никому.
func parsePrefixes(raw string) ([]netip.Prefix, error) {
	var out []netip.Prefix
	for _, part := range strings.Split(raw, ",") {
		part = strings.TrimSpace(part)
		if part == "" || strings.EqualFold(part, "none") {
			continue
		}
		if p, err := netip.ParsePrefix(part); err == nil {
			out = append(out, p.Masked())
			continue
		}
		addr, err := netip.ParseAddr(part)
		if err != nil {
			return nil, fmt.Errorf("%q: ожидается адрес или подсеть", part)
		}
		out = append(out, netip.PrefixFrom(addr.Unmap(), addr.Unmap().BitLen()))
	}
	return out, nil
}

func getEnv(key, defaultValue string) string {
	if val, ok := os.LookupEnv(key); ok && strings.TrimSpace(val) != "" {
		return strings.TrimSpace(val)
	}
	return defaultValue
}
