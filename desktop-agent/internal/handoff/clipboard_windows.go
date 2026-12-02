//go:build windows

package handoff

import (
	"errors"
	"runtime"
	"sync"
	"syscall"
	"time"
	"unicode/utf16"
	"unsafe"
)

const (
	cfUnicodeText = 13
	gmemMoveable  = 0x0002
)

var (
	user32Clip          = syscall.NewLazyDLL("user32.dll")
	kernel32Clip        = syscall.NewLazyDLL("kernel32.dll")
	procOpenClipboard   = user32Clip.NewProc("OpenClipboard")
	procCloseClipboard  = user32Clip.NewProc("CloseClipboard")
	procEmptyClipboard  = user32Clip.NewProc("EmptyClipboard")
	procGetClipboard    = user32Clip.NewProc("GetClipboardData")
	procSetClipboard    = user32Clip.NewProc("SetClipboardData")
	procGlobalAlloc     = kernel32Clip.NewProc("GlobalAlloc")
	procGlobalLock      = kernel32Clip.NewProc("GlobalLock")
	procGlobalUnlock    = kernel32Clip.NewProc("GlobalUnlock")
	procGlobalFree      = kernel32Clip.NewProc("GlobalFree")
	procLstrlenW        = kernel32Clip.NewProc("lstrlenW")
	procRtlMoveMemory   = kernel32Clip.NewProc("RtlMoveMemory")

	openClipboardBackoffs = []time.Duration{
		10 * time.Millisecond,
		20 * time.Millisecond,
		40 * time.Millisecond,
		80 * time.Millisecond,
	}
)

type windowsClipboard struct {
	mu sync.Mutex
}

func newPlatformClipboard() ClipboardProvider {
	return &windowsClipboard{}
}

// openClipboardWithRetry calls OpenClipboard(0) up to 5 times with exponential backoff
// (10ms, 20ms, 40ms, 80ms) to handle transient clipboard contention from other Windows apps.
// Caller MUST already hold runtime.LockOSThread().
func openClipboardWithRetry() error {
	var lastErr error
	for attempt := 0; attempt <= len(openClipboardBackoffs); attempt++ {
		r, _, err := procOpenClipboard.Call(0)
		if r != 0 {
			return nil
		}
		lastErr = err
		if attempt < len(openClipboardBackoffs) {
			time.Sleep(openClipboardBackoffs[attempt])
		}
	}
	if lastErr == nil {
		return errors.New("clipboard: OpenClipboard failed after retries")
	}
	return lastErr
}

func (c *windowsClipboard) Read() (string, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	return readSystemClipboard()
}

func readSystemClipboard() (string, error) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()

	if err := openClipboardWithRetry(); err != nil {
		return "", err
	}
	defer procCloseClipboard.Call()

	h, _, err := procGetClipboard.Call(cfUnicodeText)
	if h == 0 {
		return "", errors.New("clipboard empty or non-text")
	}
	ptr, _, err := procGlobalLock.Call(h)
	if ptr == 0 {
		return "", err
	}
	defer procGlobalUnlock.Call(h)

	n, _, _ := procLstrlenW.Call(ptr)
	if n == 0 {
		return "", nil
	}
	if n > 256*1024 {
		n = 256 * 1024
	}
	buf := make([]uint16, int(n))
	_, _, _ = procRtlMoveMemory.Call(
		uintptr(unsafe.Pointer(&buf[0])),
		ptr,
		uintptr(len(buf))*2,
	)
	return string(utf16.Decode(buf)), nil
}

func (c *windowsClipboard) Write(text string) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	return writeSystemClipboard(text)
}

func writeSystemClipboard(text string) error {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()

	units := utf16.Encode([]rune(text))
	units = append(units, 0) // null terminator
	byteLen := uintptr(len(units) * 2)

	hMem, _, err := procGlobalAlloc.Call(gmemMoveable, byteLen)
	if hMem == 0 {
		return err
	}
	ptr, _, err := procGlobalLock.Call(hMem)
	if ptr == 0 {
		_, _, _ = procGlobalFree.Call(hMem)
		return err
	}
	_, _, _ = procRtlMoveMemory.Call(
		ptr,
		uintptr(unsafe.Pointer(&units[0])),
		byteLen,
	)
	_, _, _ = procGlobalUnlock.Call(hMem)

	if err := openClipboardWithRetry(); err != nil {
		_, _, _ = procGlobalFree.Call(hMem)
		return err
	}
	defer procCloseClipboard.Call()

	_, _, _ = procEmptyClipboard.Call()
	res, _, err := procSetClipboard.Call(cfUnicodeText, hMem)
	if res == 0 {
		_, _, _ = procGlobalFree.Call(hMem)
		return err
	}
	// Ownership of hMem transfers to Windows upon SetClipboardData success.
	return nil
}
