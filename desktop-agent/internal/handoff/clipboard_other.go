//go:build !windows

package handoff

func newPlatformClipboard() ClipboardProvider {
	return NewMemoryClipboard()
}
