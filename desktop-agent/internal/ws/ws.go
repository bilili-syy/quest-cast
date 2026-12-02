package ws

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	wsGUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

	OpContinuation byte = 0x0
	OpText         byte = 0x1
	OpBinary       byte = 0x2
	OpClose        byte = 0x8
	OpPing         byte = 0x9
	OpPong         byte = 0xA

	// Standard RFC 6455 close status codes.
	CloseNormalClosure   uint16 = 1000
	CloseGoingAway       uint16 = 1001
	CloseProtocolError   uint16 = 1002
	ClosePolicyViolation uint16 = 1008
	CloseMessageTooBig   uint16 = 1009

	// MaxMessageSize limits reassembled message size to 16 MiB.
	MaxMessageSize = 16 * 1024 * 1024
)

var (
	ErrClosed           = errors.New("ws: connection closed")
	ErrMessageTooLarge  = errors.New("ws: message exceeds max size")
	ErrProtocolError    = errors.New("ws: protocol error")
	ErrOriginNotAllowed = errors.New("ws: origin not allowed")
)

// CloseError represents an RFC 6455 Close control frame received from the peer.
type CloseError struct {
	Code   uint16
	Reason string
}

func (e *CloseError) Error() string {
	if e.Reason != "" {
		return fmt.Sprintf("ws: closed %d (%s)", e.Code, e.Reason)
	}
	return fmt.Sprintf("ws: closed %d", e.Code)
}

// Unwrap allows errors.Is(err, io.EOF) to match CloseError for backwards compatibility.
func (e *CloseError) Unwrap() error {
	return io.EOF
}

// UpgradeOptions configures server-side WebSocket upgrade checks.
type UpgradeOptions struct {
	CheckOrigin func(*http.Request) bool
}

// DefaultCheckOrigin allows empty Origin (native clients) or same-host Origin.
func DefaultCheckOrigin(r *http.Request) bool {
	origin := strings.TrimSpace(r.Header.Get("Origin"))
	if origin == "" {
		return true
	}
	u, err := url.Parse(origin)
	if err != nil || u.Host == "" {
		return false
	}
	if u.Scheme != "http" && u.Scheme != "https" {
		return false
	}
	return strings.EqualFold(u.Host, r.Host)
}

// Conn is an RFC 6455 WebSocket connection with mutex-protected writes.
type Conn struct {
	conn       net.Conn
	br         *bufio.Reader
	bw         *bufio.Writer
	isClient   bool
	writeMu    sync.Mutex
	closed     atomic.Bool
	maxPayload atomic.Int64

	// OnPong is invoked from ReadMessage whenever a Pong (0xA) control frame is received.
	OnPong func()
}

// ComputeAcceptKey computes the RFC 6455 Sec-WebSocket-Accept header value.
func ComputeAcceptKey(key string) string {
	h := sha1.New()
	h.Write([]byte(key))
	h.Write([]byte(wsGUID))
	return base64.StdEncoding.EncodeToString(h.Sum(nil))
}

func headerContainsToken(h http.Header, name, token string) bool {
	for _, val := range h.Values(name) {
		for _, part := range strings.Split(val, ",") {
			if strings.EqualFold(strings.TrimSpace(part), token) {
				return true
			}
		}
	}
	return false
}

// Upgrade performs an RFC 6455 server handshake with default origin validation.
func Upgrade(w http.ResponseWriter, r *http.Request) (*Conn, error) {
	return UpgradeWithOptions(w, r, &UpgradeOptions{CheckOrigin: DefaultCheckOrigin})
}

// UpgradeWithOptions performs an RFC 6455 server handshake with optional origin validation.
func UpgradeWithOptions(w http.ResponseWriter, r *http.Request, opts *UpgradeOptions) (*Conn, error) {
	if r.Method != http.MethodGet {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return nil, fmt.Errorf("ws: expected GET, got %s", r.Method)
	}
	if opts != nil && opts.CheckOrigin != nil && !opts.CheckOrigin(r) {
		http.Error(w, "origin not allowed", http.StatusForbidden)
		return nil, ErrOriginNotAllowed
	}
	if !headerContainsToken(r.Header, "Connection", "upgrade") ||
		!strings.EqualFold(strings.TrimSpace(r.Header.Get("Upgrade")), "websocket") {
		http.Error(w, "websocket upgrade required", http.StatusUpgradeRequired)
		return nil, errors.New("ws: missing upgrade headers")
	}
	if strings.TrimSpace(r.Header.Get("Sec-WebSocket-Version")) != "13" {
		w.Header().Set("Sec-WebSocket-Version", "13")
		http.Error(w, "unsupported websocket version", http.StatusUpgradeRequired)
		return nil, errors.New("ws: unsupported Sec-WebSocket-Version")
	}
	key := strings.TrimSpace(r.Header.Get("Sec-WebSocket-Key"))
	if key == "" {
		http.Error(w, "missing Sec-WebSocket-Key", http.StatusBadRequest)
		return nil, errors.New("ws: missing Sec-WebSocket-Key")
	}

	hj, ok := w.(http.Hijacker)
	if !ok {
		http.Error(w, "hijacking not supported", http.StatusInternalServerError)
		return nil, errors.New("ws: ResponseWriter does not implement http.Hijacker")
	}

	netConn, rw, err := hj.Hijack()
	if err != nil {
		return nil, fmt.Errorf("ws: hijack failed: %w", err)
	}

	accept := ComputeAcceptKey(key)
	resp := "HTTP/1.1 101 Switching Protocols\r\n" +
		"Upgrade: websocket\r\n" +
		"Connection: Upgrade\r\n" +
		"Sec-WebSocket-Accept: " + accept + "\r\n\r\n"
	if _, err := rw.WriteString(resp); err != nil {
		_ = netConn.Close()
		return nil, fmt.Errorf("ws: write handshake failed: %w", err)
	}
	if err := rw.Flush(); err != nil {
		_ = netConn.Close()
		return nil, fmt.Errorf("ws: flush handshake failed: %w", err)
	}

	return &Conn{
		conn:     netConn,
		br:       rw.Reader,
		bw:       rw.Writer,
		isClient: false,
	}, nil
}

// Dial connects to a ws:// server using RFC 6455 client handshake (handy for tests and peer relays).
func Dial(ctx context.Context, rawURL string) (*Conn, error) {
	return DialWithHeaders(ctx, rawURL, nil)
}

// DialWithHeaders connects to a ws:// server with custom HTTP handshake headers (e.g. X-Cast-Token, Origin).
func DialWithHeaders(ctx context.Context, rawURL string, headers http.Header) (*Conn, error) {
	u, err := url.Parse(rawURL)
	if err != nil {
		return nil, err
	}
	if u.Scheme != "ws" {
		return nil, fmt.Errorf("ws: unsupported scheme %q (expected ws)", u.Scheme)
	}
	host := u.Host
	if !strings.Contains(host, ":") {
		host += ":80"
	}

	var d net.Dialer
	netConn, err := d.DialContext(ctx, "tcp", host)
	if err != nil {
		return nil, err
	}

	keyBytes := make([]byte, 16)
	if _, err := rand.Read(keyBytes); err != nil {
		_ = netConn.Close()
		return nil, err
	}
	key := base64.StdEncoding.EncodeToString(keyBytes)

	path := u.RequestURI()
	if path == "" {
		path = "/"
	}
	reqHost := u.Host
	if headers != nil && strings.TrimSpace(headers.Get("Host")) != "" {
		reqHost = strings.TrimSpace(headers.Get("Host"))
	}
	var sb strings.Builder
	fmt.Fprintf(&sb, "GET %s HTTP/1.1\r\nHost: %s\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: %s\r\nSec-WebSocket-Version: 13\r\n",
		path, reqHost, key)
	for k, vals := range headers {
		if strings.EqualFold(k, "Host") {
			continue
		}
		for _, v := range vals {
			fmt.Fprintf(&sb, "%s: %s\r\n", k, v)
		}
	}
	sb.WriteString("\r\n")
	reqStr := sb.String()

	bw := bufio.NewWriter(netConn)
	br := bufio.NewReader(netConn)
	if _, err := bw.WriteString(reqStr); err != nil {
		_ = netConn.Close()
		return nil, err
	}
	if err := bw.Flush(); err != nil {
		_ = netConn.Close()
		return nil, err
	}

	resp, err := http.ReadResponse(br, &http.Request{Method: http.MethodGet})
	if err != nil {
		_ = netConn.Close()
		return nil, err
	}
	if resp.StatusCode != http.StatusSwitchingProtocols {
		_ = netConn.Close()
		return nil, fmt.Errorf("ws: handshake failed with status %d", resp.StatusCode)
	}
	if resp.Header.Get("Sec-WebSocket-Accept") != ComputeAcceptKey(key) {
		_ = netConn.Close()
		return nil, errors.New("ws: invalid Sec-WebSocket-Accept")
	}

	return &Conn{
		conn:     netConn,
		br:       br,
		bw:       bw,
		isClient: true,
	}, nil
}

// RemoteAddr returns the underlying peer network address.
func (c *Conn) RemoteAddr() net.Addr {
	return c.conn.RemoteAddr()
}

// SetReadDeadline sets the read deadline on the underlying connection.
func (c *Conn) SetReadDeadline(t time.Time) error {
	return c.conn.SetReadDeadline(t)
}

// SetWriteDeadline sets the write deadline on the underlying connection under writeMu.
func (c *Conn) SetWriteDeadline(t time.Time) error {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	if c.closed.Load() {
		return ErrClosed
	}
	return c.conn.SetWriteDeadline(t)
}

// SetMaxPayloadBytes sets the maximum allowed incoming WebSocket frame/message payload size.
// Enforced BEFORE allocating the payload buffer to prevent pre-auth memory amplification.
func (c *Conn) SetMaxPayloadBytes(n int64) {
	if n <= 0 || n > MaxMessageSize {
		n = MaxMessageSize
	}
	c.maxPayload.Store(n)
}

func (c *Conn) maxPayloadBytes() int64 {
	if n := c.maxPayload.Load(); n > 0 {
		return n
	}
	return MaxMessageSize
}

// ReadMessage reads a complete WebSocket data message (OpText or OpBinary),
// automatically handling fragmented frames, Ping/Pong, and Close control frames.
func (c *Conn) ReadMessage() (byte, []byte, error) {
	var msgOp byte
	var msgBuf []byte
	inFrag := false

	for {
		fin, op, payload, err := c.readFrame()
		if err != nil {
			if errors.Is(err, ErrMessageTooLarge) {
				_ = c.CloseWithCode(CloseMessageTooBig, "message exceeds max payload")
			}
			return 0, nil, err
		}

		// Control frames have opcode >= 0x8 and may arrive between fragments.
		if op >= 0x8 {
			if !fin || len(payload) > 125 {
				_ = c.Close()
				return 0, nil, ErrProtocolError
			}
			switch op {
			case OpPing:
				_ = c.WritePong(payload)
				continue
			case OpPong:
				if c.OnPong != nil {
					c.OnPong()
				}
				continue
			case OpClose:
				_ = c.writeFrameWithDeadline(OpClose, payload, time.Now().Add(500*time.Millisecond))
				_ = c.Close()
				if len(payload) >= 2 {
					code := binary.BigEndian.Uint16(payload[:2])
					reason := string(payload[2:])
					return 0, nil, &CloseError{Code: code, Reason: reason}
				}
				return 0, nil, io.EOF
			default:
				_ = c.Close()
				return 0, nil, ErrProtocolError
			}
		}

		switch op {
		case OpText, OpBinary:
			if inFrag {
				_ = c.Close()
				return 0, nil, ErrProtocolError
			}
			if fin {
				return op, payload, nil
			}
			msgOp = op
			msgBuf = append(msgBuf[:0], payload...)
			inFrag = true

		case OpContinuation:
			if !inFrag {
				_ = c.Close()
				return 0, nil, ErrProtocolError
			}
			if int64(len(msgBuf))+int64(len(payload)) > c.maxPayloadBytes() {
				_ = c.CloseWithCode(CloseMessageTooBig, "message exceeds max payload")
				return 0, nil, ErrMessageTooLarge
			}
			msgBuf = append(msgBuf, payload...)
			if fin {
				return msgOp, msgBuf, nil
			}

		default:
			_ = c.Close()
			return 0, nil, ErrProtocolError
		}
	}
}

func (c *Conn) readFrame() (fin bool, opcode byte, payload []byte, err error) {
	var hdr [2]byte
	if _, err = io.ReadFull(c.br, hdr[:]); err != nil {
		return false, 0, nil, err
	}

	fin = (hdr[0] & 0x80) != 0
	rsv := hdr[0] & 0x70
	if rsv != 0 {
		return false, 0, nil, ErrProtocolError
	}
	opcode = hdr[0] & 0x0F
	masked := (hdr[1] & 0x80) != 0
	length := uint64(hdr[1] & 0x7F)

	// RFC 6455: server MUST expect masked frames from clients.
	if !c.isClient && !masked {
		return false, 0, nil, ErrProtocolError
	}

	switch length {
	case 126:
		var ext [2]byte
		if _, err = io.ReadFull(c.br, ext[:]); err != nil {
			return false, 0, nil, err
		}
		length = uint64(binary.BigEndian.Uint16(ext[:]))
	case 127:
		var ext [8]byte
		if _, err = io.ReadFull(c.br, ext[:]); err != nil {
			return false, 0, nil, err
		}
		if ext[0]&0x80 != 0 {
			return false, 0, nil, ErrProtocolError
		}
		length = binary.BigEndian.Uint64(ext[:])
	}

	// Enforce per-connection payload limit BEFORE allocating payload buffer!
	if length > uint64(c.maxPayloadBytes()) {
		return false, 0, nil, ErrMessageTooLarge
	}

	var maskKey [4]byte
	if masked {
		if _, err = io.ReadFull(c.br, maskKey[:]); err != nil {
			return false, 0, nil, err
		}
	}

	payload = make([]byte, int(length))
	if length > 0 {
		if _, err = io.ReadFull(c.br, payload); err != nil {
			return false, 0, nil, err
		}
		if masked {
			for i := range payload {
				payload[i] ^= maskKey[i%4]
			}
		}
	}

	return fin, opcode, payload, nil
}

// WriteText writes a UTF-8 text frame.
func (c *Conn) WriteText(data []byte) error {
	return c.writeFrame(OpText, data)
}

// WriteTextWithDeadline atomically sets the write deadline and writes a UTF-8 text frame under writeMu.
func (c *Conn) WriteTextWithDeadline(data []byte, deadline time.Time) error {
	return c.writeFrameWithDeadline(OpText, data, deadline)
}

// WriteBinary writes a binary frame.
func (c *Conn) WriteBinary(data []byte) error {
	return c.writeFrame(OpBinary, data)
}

// WriteBinaryWithDeadline atomically sets the write deadline and writes a binary frame under writeMu.
func (c *Conn) WriteBinaryWithDeadline(data []byte, deadline time.Time) error {
	return c.writeFrameWithDeadline(OpBinary, data, deadline)
}

// WriteJSON marshals v as JSON and writes it as a text frame.
func (c *Conn) WriteJSON(v any) error {
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	return c.writeFrame(OpText, b)
}

// WritePing sends a Ping control frame.
func (c *Conn) WritePing(data []byte) error {
	if len(data) > 125 {
		data = data[:125]
	}
	return c.writeFrame(OpPing, data)
}

// WritePingWithDeadline atomically sets the write deadline and sends a Ping control frame under writeMu.
func (c *Conn) WritePingWithDeadline(data []byte, deadline time.Time) error {
	if len(data) > 125 {
		data = data[:125]
	}
	return c.writeFrameWithDeadline(OpPing, data, deadline)
}

// WritePong sends a Pong control frame.
func (c *Conn) WritePong(data []byte) error {
	if len(data) > 125 {
		data = data[:125]
	}
	return c.writeFrameWithDeadline(OpPong, data, time.Now().Add(5*time.Second))
}

// WriteFragmented writes a message split into multiple frames (primarily useful for testing & large streaming).
func (c *Conn) WriteFragmented(opcode byte, chunks [][]byte) error {
	if len(chunks) == 0 {
		return c.writeFrame(opcode, nil)
	}
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	if c.closed.Load() {
		return ErrClosed
	}
	for i, chunk := range chunks {
		op := OpContinuation
		if i == 0 {
			op = opcode
		}
		fin := i == len(chunks)-1
		if err := c.writeRawFrameLocked(fin, op, chunk); err != nil {
			return err
		}
	}
	return c.bw.Flush()
}

func (c *Conn) writeFrame(opcode byte, payload []byte) error {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	if c.closed.Load() {
		return ErrClosed
	}
	if err := c.writeRawFrameLocked(true, opcode, payload); err != nil {
		return err
	}
	return c.bw.Flush()
}

func (c *Conn) writeFrameWithDeadline(opcode byte, payload []byte, deadline time.Time) error {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	if c.closed.Load() {
		return ErrClosed
	}
	if err := c.conn.SetWriteDeadline(deadline); err != nil {
		return err
	}
	if err := c.writeRawFrameLocked(true, opcode, payload); err != nil {
		return err
	}
	return c.bw.Flush()
}

func (c *Conn) writeRawFrameLocked(fin bool, opcode byte, payload []byte) error {
	var header [14]byte
	b0 := opcode & 0x0F
	if fin {
		b0 |= 0x80
	}
	header[0] = b0

	maskBit := byte(0)
	if c.isClient {
		maskBit = 0x80
	}

	n := len(payload)
	idx := 2
	switch {
	case n < 126:
		header[1] = maskBit | byte(n)
	case n <= 65535:
		header[1] = maskBit | 126
		binary.BigEndian.PutUint16(header[2:4], uint16(n))
		idx = 4
	default:
		header[1] = maskBit | 127
		binary.BigEndian.PutUint64(header[2:10], uint64(n))
		idx = 10
	}

	var maskKey [4]byte
	if c.isClient {
		if _, err := rand.Read(maskKey[:]); err != nil {
			return err
		}
		copy(header[idx:idx+4], maskKey[:])
		idx += 4
	}

	if _, err := c.bw.Write(header[:idx]); err != nil {
		return err
	}
	if n > 0 {
		if c.isClient {
			masked := make([]byte, n)
			for i := 0; i < n; i++ {
				masked[i] = payload[i] ^ maskKey[i%4]
			}
			if _, err := c.bw.Write(masked); err != nil {
				return err
			}
		} else {
			if _, err := c.bw.Write(payload); err != nil {
				return err
			}
		}
	}
	return nil
}

// CloseWithCode sends a Close control frame with an RFC 6455 status code and reason, then closes the connection.
func (c *Conn) CloseWithCode(code uint16, reason string) error {
	if !c.closed.CompareAndSwap(false, true) {
		return nil
	}
	if len(reason) > 123 {
		reason = reason[:123]
	}
	payload := make([]byte, 2+len(reason))
	binary.BigEndian.PutUint16(payload[:2], code)
	copy(payload[2:], reason)

	c.writeMu.Lock()
	_ = c.conn.SetWriteDeadline(time.Now().Add(500 * time.Millisecond))
	_ = c.writeRawFrameLocked(true, OpClose, payload)
	_ = c.bw.Flush()
	c.writeMu.Unlock()
	return c.conn.Close()
}

// Close closes the WebSocket connection cleanly (idempotent).
func (c *Conn) Close() error {
	if !c.closed.CompareAndSwap(false, true) {
		return nil
	}
	c.writeMu.Lock()
	_ = c.conn.SetWriteDeadline(time.Now().Add(500 * time.Millisecond))
	_ = c.writeRawFrameLocked(true, OpClose, nil)
	_ = c.bw.Flush()
	c.writeMu.Unlock()
	return c.conn.Close()
}
