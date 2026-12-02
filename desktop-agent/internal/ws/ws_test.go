package ws

import (
	"bytes"
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestComputeAcceptKeyRFC6455Vector(t *testing.T) {
	// Official RFC 6455 Section 1.3 test vector
	got := ComputeAcceptKey("dGhlIHNhbXBsZSBub25jZQ==")
	want := "s3pPLMBiTxaQ9kYGzzhZRbK+xOo="
	if got != want {
		t.Fatalf("ComputeAcceptKey = %q, want %q", got, want)
	}
}

func TestWebSocketFramingAndSizes(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, err := Upgrade(w, r)
		if err != nil {
			t.Errorf("Upgrade failed: %v", err)
			return
		}
		defer c.Close()

		for {
			op, msg, err := c.ReadMessage()
			if err != nil {
				return
			}
			switch op {
			case OpText:
				if err := c.WriteText(msg); err != nil {
					return
				}
			case OpBinary:
				if err := c.WriteBinary(msg); err != nil {
					return
				}
			}
		}
	}))
	defer srv.Close()

	wsURL := "ws" + strings.TrimPrefix(srv.URL, "http")
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	client, err := Dial(ctx, wsURL)
	if err != nil {
		t.Fatalf("Dial failed: %v", err)
	}
	defer client.Close()

	// 1. Short text message (< 126 bytes)
	shortText := []byte("hello questcast 你好")
	if err := client.WriteText(shortText); err != nil {
		t.Fatalf("WriteText failed: %v", err)
	}
	op, got, err := client.ReadMessage()
	if err != nil || op != OpText || !bytes.Equal(got, shortText) {
		t.Fatalf("short text echo mismatch: op=%d err=%v got=%q", op, err, got)
	}

	// 2. 16-bit extended length binary message (4096 bytes)
	medBin := bytes.Repeat([]byte{0xAB, 0xCD, 0xEF, 0x01}, 1024)
	if err := client.WriteBinary(medBin); err != nil {
		t.Fatalf("WriteBinary(4KB) failed: %v", err)
	}
	op, got, err = client.ReadMessage()
	if err != nil || op != OpBinary || !bytes.Equal(got, medBin) {
		t.Fatalf("4KB binary echo mismatch: op=%d len=%d err=%v", op, len(got), err)
	}

	// 3. 64-bit extended length binary message (100KB > 65535)
	bigBin := make([]byte, 100*1024)
	for i := range bigBin {
		bigBin[i] = byte(i * 31)
	}
	if err := client.WriteBinary(bigBin); err != nil {
		t.Fatalf("WriteBinary(100KB) failed: %v", err)
	}
	op, got, err = client.ReadMessage()
	if err != nil || op != OpBinary || !bytes.Equal(got, bigBin) {
		t.Fatalf("100KB binary echo mismatch: op=%d len=%d err=%v", op, len(got), err)
	}

	// 4. Fragmented message reassembly + interleaved Ping
	chunks := [][]byte{[]byte("part1-"), []byte("part2-"), []byte("part3")}
	if err := client.WritePing([]byte("ping-check")); err != nil {
		t.Fatalf("WritePing failed: %v", err)
	}
	if err := client.WriteFragmented(OpText, chunks); err != nil {
		t.Fatalf("WriteFragmented failed: %v", err)
	}
	op, got, err = client.ReadMessage()
	if err != nil || op != OpText || string(got) != "part1-part2-part3" {
		t.Fatalf("fragmented echo mismatch: op=%d err=%v got=%q", op, err, got)
	}

	// 5. Concurrent writes safety
	var wg sync.WaitGroup
	for i := 0; i < 10; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_ = client.WriteText([]byte("concurrent-msg"))
		}()
	}
	wg.Wait()
	for i := 0; i < 10; i++ {
		if _, msg, err := client.ReadMessage(); err != nil || string(msg) != "concurrent-msg" {
			t.Fatalf("concurrent echo %d failed: err=%v msg=%q", i, err, msg)
		}
	}
}

func TestWebSocketOriginCheckAndCloseCode(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, err := UpgradeWithOptions(w, r, &UpgradeOptions{
			CheckOrigin: DefaultCheckOrigin,
		})
		if err != nil {
			return
		}
		_ = c.CloseWithCode(ClosePolicyViolation, "auth required")
	}))
	defer srv.Close()

	wsURL := "ws" + strings.TrimPrefix(srv.URL, "http")
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()

	// Foreign Origin is rejected with 403
	badHeaders := http.Header{"Origin": []string{"https://evil.example.com"}}
	if _, err := DialWithHeaders(ctx, wsURL, badHeaders); err == nil || !strings.Contains(err.Error(), "403") {
		t.Fatalf("expected 403 for foreign origin, got err=%v", err)
	}

	// Same-origin succeeds and receives 1008 CloseError
	goodHeaders := http.Header{"Origin": []string{srv.URL}}
	c, err := DialWithHeaders(ctx, wsURL, goodHeaders)
	if err != nil {
		t.Fatalf("same-origin dial failed: %v", err)
	}
	defer c.Close()

	_, _, err = c.ReadMessage()
	var closeErr *CloseError
	if err == nil {
		t.Fatalf("expected CloseError, got nil")
	}
	if ce, ok := err.(*CloseError); !ok || ce.Code != ClosePolicyViolation {
		t.Fatalf("expected CloseError code 1008, got %T %v", err, err)
	} else {
		closeErr = ce
	}
	if closeErr.Reason != "auth required" {
		t.Fatalf("unexpected close reason: %q", closeErr.Reason)
	}
}

func TestWebSocketMaxPayloadOnPongAndWriteWithDeadline(t *testing.T) {
	pongCh := make(chan struct{}, 1)
	tooLargeCh := make(chan error, 1)

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, err := Upgrade(w, r)
		if err != nil {
			return
		}
		defer c.Close()
		c.SetMaxPayloadBytes(1024)
		c.OnPong = func() {
			select {
			case pongCh <- struct{}{}:
			default:
			}
		}
		_ = c.WritePingWithDeadline([]byte("hb"), time.Now().Add(2*time.Second))
		for {
			_, _, err := c.ReadMessage()
			if err != nil {
				tooLargeCh <- err
				return
			}
		}
	}))
	defer srv.Close()

	wsURL := "ws" + strings.TrimPrefix(srv.URL, "http")
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()

	client, err := Dial(ctx, wsURL)
	if err != nil {
		t.Fatalf("Dial failed: %v", err)
	}
	defer client.Close()

	// Client reads in background so it auto-replies Pong to server Ping
	readDone := make(chan struct{})
	go func() {
		defer close(readDone)
		_, _, _ = client.ReadMessage()
	}()

	select {
	case <-pongCh:
	case <-time.After(2 * time.Second):
		t.Fatalf("expected OnPong callback to fire")
	}

	// Send oversized 2048-byte message (> 1024 limit) -> server rejects with ErrMessageTooLarge
	if err := client.WriteTextWithDeadline(bytes.Repeat([]byte("A"), 2048), time.Now().Add(2*time.Second)); err != nil {
		t.Fatalf("client write failed: %v", err)
	}
	select {
	case err := <-tooLargeCh:
		if err != ErrMessageTooLarge {
			t.Fatalf("expected ErrMessageTooLarge on server, got %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatalf("timed out waiting for server ErrMessageTooLarge")
	}
	<-readDone
}
