package metadata

// Данный файл acoustic_fingerprint.go снимает акустический отпечаток Chromaprint утилитой fpcalc,
// которая входит в образ poisq (пакет chromaprint Alpine). По отпечатку AcoustID находит запись
// в MusicBrainz даже у файла без тегов — так же, как кнопка «Scan» в MusicBrainz Picard.

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"os/exec"
	"regexp"
	"strings"
	"time"
)

const (
	// fingerprinterVersion меняется вместе с аргументами fpcalc или разбором его ответа: смена версии
	// заново ставит в очередь отпечатки всех треков.
	fingerprinterVersion = 1

	fingerprintLengthSeconds = 120
	fingerprintTimeout       = 60 * time.Second
	fingerprintStdoutMax     = 64 << 10
	fingerprintStderrMax     = 4 << 10
	fingerprintMaxBytes      = 16 << 10
	fingerprintMinDuration   = 1.0
	fingerprintMaxDuration   = 6 * 60 * 60.0
	fpcalcVersionTimeout     = 5 * time.Second
)

// ErrFingerprinterUnavailable — fpcalc нет в системе (старый или самодельный образ): распознавание выключено.
var ErrFingerprinterUnavailable = errors.New("fpcalc (chromaprint) is not installed")

var (
	fingerprintPattern   = regexp.MustCompile(`^[A-Za-z0-9_-]+$`)
	fpcalcVersionPattern = regexp.MustCompile(`fpcalc version ([0-9]+(?:\.[0-9]+){0,3})`)
)

// AcousticFingerprint — отпечаток Chromaprint и длительность декодированного звука.
type AcousticFingerprint struct {
	Fingerprint string
	Duration    float64 // секунды
}

// AcousticFingerprinter снимает отпечаток файла; путь уже проверен PathGuard.
type AcousticFingerprinter interface {
	Fingerprint(ctx context.Context, path string) (AcousticFingerprint, error)
	Version() string
}

// FPCalcFingerprinter запускает fpcalc с фиксированными аргументами.
type FPCalcFingerprinter struct {
	executable string
	version    string
	timeout    time.Duration
}

// NewFPCalcFingerprinter находит fpcalc и узнаёт его версию. При отсутствии утилиты возвращает
// ErrFingerprinterUnavailable: остальные сервисы poisq работают и без неё.
func NewFPCalcFingerprinter(ctx context.Context, executable string) (*FPCalcFingerprinter, error) {
	if strings.TrimSpace(executable) == "" {
		executable = "fpcalc"
	}
	resolved, err := exec.LookPath(executable)
	if err != nil {
		return nil, ErrFingerprinterUnavailable
	}
	version, err := probeFPCalcVersion(ctx, resolved)
	if err != nil {
		return nil, err
	}
	return &FPCalcFingerprinter{executable: resolved, version: version, timeout: fingerprintTimeout}, nil
}

func probeFPCalcVersion(ctx context.Context, executable string) (string, error) {
	versionCtx, cancel := context.WithTimeout(ctx, fpcalcVersionTimeout)
	defer cancel()
	stdout := &limitedBuffer{limit: fingerprintStderrMax}
	command := exec.CommandContext(versionCtx, executable, "-version")
	command.Stdout = stdout
	command.Stderr = io.Discard
	if err := command.Run(); err != nil || stdout.overflow {
		return "", fmt.Errorf("fpcalc version check failed")
	}
	match := fpcalcVersionPattern.FindStringSubmatch(stdout.String())
	if match == nil {
		return "", fmt.Errorf("fpcalc version is not recognized")
	}
	return match[1], nil
}

// Version — версия Chromaprint, например «1.6.0».
func (f *FPCalcFingerprinter) Version() string { return f.version }

func (f *FPCalcFingerprinter) Fingerprint(ctx context.Context, path string) (AcousticFingerprint, error) {
	// Путь абсолютный (его вернул PathGuard), поэтому fpcalc не примет его за ключ; проверяем на всякий случай.
	if path == "" || strings.HasPrefix(path, "-") {
		return AcousticFingerprint{}, fmt.Errorf("invalid audio path")
	}
	timeout := f.timeout
	if timeout <= 0 || timeout > 5*time.Minute {
		timeout = fingerprintTimeout
	}
	runCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	stdout := &limitedBuffer{limit: fingerprintStdoutMax}
	stderr := &limitedBuffer{limit: fingerprintStderrMax}
	command := exec.CommandContext(runCtx, f.executable, "-json", "-length", fmt.Sprint(fingerprintLengthSeconds), path)
	command.Stdout = stdout
	command.Stderr = stderr
	err := command.Run()
	if runCtx.Err() != nil {
		return AcousticFingerprint{}, fmt.Errorf("отпечаток не снят за отведённое время (timeout): %w", runCtx.Err())
	}
	if stdout.overflow {
		return AcousticFingerprint{}, fmt.Errorf("fingerprint output exceeds limit")
	}
	if err != nil {
		// Текст stderr fpcalc содержит путь к файлу; наружу уходит только общий смысл.
		return AcousticFingerprint{}, fmt.Errorf("fpcalc не смог прочитать звук файла")
	}
	return parseFPCalcJSON([]byte(stdout.String()))
}

func parseFPCalcJSON(raw []byte) (AcousticFingerprint, error) {
	var parsed struct {
		Duration    *float64 `json:"duration"`
		Fingerprint string   `json:"fingerprint"`
	}
	if err := json.Unmarshal(raw, &parsed); err != nil {
		return AcousticFingerprint{}, fmt.Errorf("invalid fpcalc output")
	}
	if parsed.Duration == nil {
		return AcousticFingerprint{}, fmt.Errorf("fpcalc output has no duration")
	}
	duration := *parsed.Duration
	if math.IsNaN(duration) || math.IsInf(duration, 0) || duration < fingerprintMinDuration || duration > fingerprintMaxDuration {
		return AcousticFingerprint{}, fmt.Errorf("audio duration is out of range")
	}
	if len(parsed.Fingerprint) == 0 || len(parsed.Fingerprint) > fingerprintMaxBytes || !fingerprintPattern.MatchString(parsed.Fingerprint) {
		return AcousticFingerprint{}, fmt.Errorf("invalid fingerprint")
	}
	return AcousticFingerprint{Fingerprint: parsed.Fingerprint, Duration: duration}, nil
}
