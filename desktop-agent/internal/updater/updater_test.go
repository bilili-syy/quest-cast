package updater

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestCompareSemver(t *testing.T) {
	cases := []struct {
		a, b string
		want int
	}{
		{"1.0.0", "1.0.0", 0},
		{"v1.0.0", "1.0.0", 0},
		{"1.0.0", "1.0.1", -1},
		{"1.2.0", "1.10.0", -1},
		{"2.0.0", "1.9.9", 1},
		{"1.0.0-beta.1", "1.0.0", -1},
		{"1.0.0", "1.0.0-rc.1", 1},
	}
	for _, tc := range cases {
		if got := CompareSemver(tc.a, tc.b); got != tc.want {
			t.Fatalf("CompareSemver(%q, %q) = %d, want %d", tc.a, tc.b, got, tc.want)
		}
	}
}

func TestValidateDownloadURLAndVerifySHA256(t *testing.T) {
	// Strict HTTPS allowed
	if err := ValidateDownloadURL("https://example.com/app.exe"); err != nil {
		t.Fatalf("expected https URL valid: %v", err)
	}
	if err := ValidateManifestURL("https://example.com/version.json"); err != nil {
		t.Fatalf("expected https manifest URL valid: %v", err)
	}
	// Loopback HTTP allowed for local dev/testing
	for _, lo := range []string{
		"http://127.0.0.1:8080/app.exe",
		"http://localhost:8080/version.json",
		"http://[::1]:8080/app.exe",
	} {
		if err := ValidateDownloadURL(lo); err != nil {
			t.Fatalf("expected loopback http URL %q valid: %v", lo, err)
		}
	}
	// External plain HTTP REJECTED by default (release mode)
	for _, insecure := range []string{
		"http://evil.com/app.exe",
		"http://192.168.1.10:8080/app.exe",
	} {
		if err := ValidateDownloadURL(insecure); err == nil {
			t.Fatalf("expected external insecure http URL %q to be rejected", insecure)
		}
		if err := ValidateURL(insecure, true); err != nil {
			t.Fatalf("expected external http URL %q allowed when allowInsecureHTTP=true: %v", insecure, err)
		}
	}
	for _, bad := range []string{"", "javascript:alert(1)", "file:///C:/Windows/cmd.exe", "ftp://example.com/a", "https:///nohost"} {
		if err := ValidateDownloadURL(bad); err == nil {
			t.Fatalf("expected URL %q to be rejected", bad)
		}
	}

	payload := []byte("questlinkcast-release-binary-bytes")
	sum := sha256.Sum256(payload)
	hexSum := hex.EncodeToString(sum[:])

	if err := VerifySHA256(payload, hexSum); err != nil {
		t.Fatalf("expected matching sha256 to verify: %v", err)
	}
	if err := VerifySHA256(payload, "deadbeef"); err == nil {
		t.Fatalf("expected short sha256 to fail")
	}
	if err := VerifySHA256([]byte("tampered"), hexSum); err == nil {
		t.Fatalf("expected mismatched sha256 to fail")
	}
}

func TestCheckUpdateLifecycle(t *testing.T) {
	// 1. Unconfigured URL returns friendly non-error result
	unconf, err := Check(context.Background(), "", "1.0.0", 100)
	if err != nil {
		t.Fatalf("unconfigured Check should not error: %v", err)
	}
	if unconf.Configured || unconf.UpdateAvailable || unconf.Message == "" {
		t.Fatalf("unexpected unconfigured result: %+v", unconf)
	}

	// 2. Valid manifest with newer build triggers UpdateAvailable=true
	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/newer.json":
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{
				"desktop": {
					"versionName": "1.1.0",
					"buildNumber": 110,
					"releaseNotes": "新增系统托盘与离线激活支持",
					"downloadUrl": "https://example.com/questcast-1.1.0.exe",
					"sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
					"mandatory": true
				}
			}`))
		case "/same.json":
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{
				"desktop": {
					"versionName": "1.0.0",
					"buildNumber": 100,
					"releaseNotes": "初始版本",
					"downloadUrl": "https://example.com/questcast-1.0.0.exe",
					"sha256": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
					"mandatory": false
				}
			}`))
		case "/badscheme.json":
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{
				"desktop": {
					"versionName": "2.0.0",
					"buildNumber": 200,
					"downloadUrl": "javascript:alert(1)"
				}
			}`))
		case "/insecurehttp.json":
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{
				"desktop": {
					"versionName": "2.0.0",
					"buildNumber": 200,
					"downloadUrl": "http://evil.com/app.exe"
				}
			}`))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer ts.Close()

	resNew, err := Check(context.Background(), ts.URL+"/newer.json", "1.0.0", 100)
	if err != nil {
		t.Fatalf("Check newer failed: %v", err)
	}
	if !resNew.Configured || !resNew.UpdateAvailable || !resNew.Mandatory || resNew.Latest == nil || resNew.Latest.VersionName != "1.1.0" {
		t.Fatalf("unexpected newer CheckResult: %+v", resNew)
	}

	resSame, err := Check(context.Background(), ts.URL+"/same.json", "1.0.0", 100)
	if err != nil {
		t.Fatalf("Check same failed: %v", err)
	}
	if resSame.UpdateAvailable {
		t.Fatalf("expected UpdateAvailable=false for same version, got %+v", resSame)
	}

	if _, err := Check(context.Background(), ts.URL+"/badscheme.json", "1.0.0", 100); err == nil {
		t.Fatalf("expected invalid downloadUrl scheme to fail")
	}

	if _, err := Check(context.Background(), ts.URL+"/insecurehttp.json", "1.0.0", 100); err == nil {
		t.Fatalf("expected external plain http downloadUrl to be rejected")
	}
}
