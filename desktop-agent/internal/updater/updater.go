package updater

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"questcast-desktop/internal/buildinfo"
)

const (
	maxManifestBytes = 1024 * 1024 // 1 MiB
	defaultTimeout   = 10 * time.Second
)

// Manifest matches docs/version.example.json.
type Manifest struct {
	Android *AndroidRelease `json:"android,omitempty"`
	Desktop *DesktopRelease `json:"desktop,omitempty"`
}

// AndroidRelease describes an Android client release entry.
type AndroidRelease struct {
	VersionName  string `json:"versionName"`
	VersionCode  int    `json:"versionCode"`
	ReleaseNotes string `json:"releaseNotes"`
	DownloadURL  string `json:"downloadUrl"`
	SHA256       string `json:"sha256"`
	Mandatory    bool   `json:"mandatory"`
}

// DesktopRelease describes a desktop agent release entry.
type DesktopRelease struct {
	VersionName  string `json:"versionName"`
	BuildNumber  int    `json:"buildNumber"`
	ReleaseNotes string `json:"releaseNotes"`
	DownloadURL  string `json:"downloadUrl"`
	SHA256       string `json:"sha256"`
	Mandatory    bool   `json:"mandatory"`
}

// CheckResult is returned by Check and exposed by /api/admin/update/check.
type CheckResult struct {
	Configured      bool            `json:"configured"`
	CurrentVersion  string          `json:"currentVersion"`
	CurrentBuild    int             `json:"currentBuild"`
	UpdateAvailable bool            `json:"updateAvailable"`
	Latest          *DesktopRelease `json:"latest,omitempty"`
	DownloadURL     string          `json:"downloadUrl,omitempty"`
	SHA256          string          `json:"sha256,omitempty"`
	ReleaseNotes    string          `json:"releaseNotes,omitempty"`
	Mandatory       bool            `json:"mandatory,omitempty"`
	CheckedAtMs     int64           `json:"checkedAtMs"`
	Message         string          `json:"message,omitempty"`
}

func isLoopbackHost(host string) bool {
	h := strings.ToLower(strings.TrimSpace(host))
	if h == "localhost" {
		return true
	}
	ip := net.ParseIP(h)
	return ip != nil && ip.IsLoopback()
}

// ValidateURL ensures a URL uses https:// by default.
// Plain http:// is allowed ONLY for loopback hosts (127.0.0.1, localhost, ::1) or when allowInsecureHTTP is true.
func ValidateURL(rawURL string, allowInsecureHTTP bool) error {
	trimmed := strings.TrimSpace(rawURL)
	if trimmed == "" {
		return errors.New("empty URL")
	}
	u, err := url.Parse(trimmed)
	if err != nil {
		return fmt.Errorf("invalid URL: %w", err)
	}
	if strings.TrimSpace(u.Host) == "" || strings.TrimSpace(u.Hostname()) == "" {
		return errors.New("URL missing host")
	}
	scheme := strings.ToLower(u.Scheme)
	switch scheme {
	case "https":
		return nil
	case "http":
		if allowInsecureHTTP || isLoopbackHost(u.Hostname()) {
			return nil
		}
		return fmt.Errorf("insecure http:// URL not allowed for host %q (https:// required)", u.Hostname())
	default:
		return fmt.Errorf("unsupported URL scheme %q (https:// required)", u.Scheme)
	}
}

// ValidateDownloadURL validates a release download URL using strict HTTPS (loopback HTTP or debug builds allowed).
func ValidateDownloadURL(rawURL string) error {
	return ValidateURL(rawURL, buildinfo.IsDebugBuild())
}

// ValidateManifestURL validates an update manifest URL using strict HTTPS (loopback HTTP or debug builds allowed).
func ValidateManifestURL(rawURL string) error {
	return ValidateURL(rawURL, buildinfo.IsDebugBuild())
}

// CompareSemver compares two semantic version strings (e.g. "1.2.3", "v1.10.0-beta.1").
// Returns -1 if a < b, 0 if a == b, and 1 if a > b.
func CompareSemver(a, b string) int {
	pa, preA := parseSemver(a)
	pb, preB := parseSemver(b)
	for i := 0; i < 3; i++ {
		if pa[i] < pb[i] {
			return -1
		}
		if pa[i] > pb[i] {
			return 1
		}
	}
	if preA == preB {
		return 0
	}
	// A release without pre-release tag is newer than a pre-release of the same core version.
	if preA == "" {
		return 1
	}
	if preB == "" {
		return -1
	}
	if preA < preB {
		return -1
	}
	return 1
}

func parseSemver(v string) ([3]int, string) {
	var parts [3]int
	s := strings.TrimSpace(v)
	s = strings.TrimPrefix(strings.TrimPrefix(s, "v"), "V")
	if idx := strings.IndexByte(s, '+'); idx >= 0 {
		s = s[:idx]
	}
	var pre string
	if idx := strings.IndexByte(s, '-'); idx >= 0 {
		pre = s[idx+1:]
		s = s[:idx]
	}
	segs := strings.Split(s, ".")
	for i := 0; i < len(segs) && i < 3; i++ {
		n, err := strconv.Atoi(strings.TrimSpace(segs[i]))
		if err == nil && n >= 0 {
			parts[i] = n
		}
	}
	return parts, pre
}

// VerifySHA256 verifies that data matches expectedHex (64 hex characters, case-insensitive).
func VerifySHA256(data []byte, expectedHex string) error {
	want := strings.ToLower(strings.TrimSpace(expectedHex))
	if len(want) != 64 {
		return fmt.Errorf("invalid sha256 length: got %d, want 64 hex chars", len(want))
	}
	if _, err := hex.DecodeString(want); err != nil {
		return fmt.Errorf("invalid sha256 hex: %w", err)
	}
	sum := sha256.Sum256(data)
	got := hex.EncodeToString(sum[:])
	if subtle.ConstantTimeCompare([]byte(got), []byte(want)) != 1 {
		return fmt.Errorf("sha256 mismatch: got %s, want %s", got, want)
	}
	return nil
}

// Check fetches and parses manifestURL and compares it against currentVersion and currentBuild.
func Check(ctx context.Context, manifestURL, currentVersion string, currentBuild int) (CheckResult, error) {
	return CheckWithOptions(ctx, &http.Client{Timeout: defaultTimeout}, manifestURL, currentVersion, currentBuild, buildinfo.IsDebugBuild())
}

// CheckWithClient fetches manifestURL using the provided http.Client.
func CheckWithClient(ctx context.Context, client *http.Client, manifestURL, currentVersion string, currentBuild int) (CheckResult, error) {
	return CheckWithOptions(ctx, client, manifestURL, currentVersion, currentBuild, buildinfo.IsDebugBuild())
}

// CheckWithOptions fetches manifestURL using the provided http.Client and HTTP policy.
func CheckWithOptions(ctx context.Context, client *http.Client, manifestURL, currentVersion string, currentBuild int, allowInsecureHTTP bool) (CheckResult, error) {
	nowMs := time.Now().UnixMilli()
	base := CheckResult{
		CurrentVersion: strings.TrimSpace(currentVersion),
		CurrentBuild:   currentBuild,
		CheckedAtMs:    nowMs,
	}

	manifestURL = strings.TrimSpace(manifestURL)
	if manifestURL == "" {
		base.Configured = false
		base.Message = "未配置更新检查地址（可在高级设置中填写 HTTPS version.json 地址）"
		return base, nil
	}
	if err := ValidateURL(manifestURL, allowInsecureHTTP); err != nil {
		return base, fmt.Errorf("invalid manifest URL: %w", err)
	}
	base.Configured = true

	if client == nil {
		client = &http.Client{Timeout: defaultTimeout}
	}

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, manifestURL, nil)
	if err != nil {
		return base, fmt.Errorf("create update request: %w", err)
	}
	req.Header.Set("Accept", "application/json")
	req.Header.Set("User-Agent", "QuestLinkCast-Desktop/"+base.CurrentVersion)

	resp, err := client.Do(req)
	if err != nil {
		return base, fmt.Errorf("fetch update manifest: %w", err)
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		return base, fmt.Errorf("update manifest returned HTTP %d", resp.StatusCode)
	}

	raw, err := io.ReadAll(io.LimitReader(resp.Body, maxManifestBytes+1))
	if err != nil {
		return base, fmt.Errorf("read update manifest: %w", err)
	}
	if len(raw) > maxManifestBytes {
		return base, errors.New("update manifest exceeds maximum allowed size")
	}

	var manifest Manifest
	if err := json.Unmarshal(raw, &manifest); err != nil {
		return base, fmt.Errorf("parse update manifest: %w", err)
	}
	if manifest.Desktop == nil {
		return base, errors.New("update manifest missing desktop section")
	}

	desk := *manifest.Desktop
	if strings.TrimSpace(desk.DownloadURL) != "" {
		if err := ValidateURL(desk.DownloadURL, allowInsecureHTTP); err != nil {
			return base, fmt.Errorf("invalid desktop downloadUrl: %w", err)
		}
	}

	updateAvailable := false
	if desk.BuildNumber > 0 && currentBuild > 0 {
		if desk.BuildNumber > currentBuild {
			updateAvailable = true
		} else if desk.BuildNumber == currentBuild && CompareSemver(desk.VersionName, currentVersion) > 0 {
			updateAvailable = true
		}
	} else if CompareSemver(desk.VersionName, currentVersion) > 0 {
		updateAvailable = true
	}

	base.UpdateAvailable = updateAvailable
	base.Latest = &desk
	base.DownloadURL = desk.DownloadURL
	base.SHA256 = desk.SHA256
	base.ReleaseNotes = desk.ReleaseNotes
	base.Mandatory = desk.Mandatory
	if updateAvailable {
		base.Message = fmt.Sprintf("发现新版本 v%s (Build %d)", desk.VersionName, desk.BuildNumber)
	} else {
		base.Message = "当前已是最新版本"
	}
	return base, nil
}
