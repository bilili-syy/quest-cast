//go:build !windows

package input

import (
	"fmt"

	"questcast-desktop/internal/protocol"
)

type otherBackend struct{}

func newPlatformBackend() Backend {
	return &otherBackend{}
}

func (b *otherBackend) Execute(ev protocol.ControlInputPayload) error {
	return fmt.Errorf("%w (action=%s)", ErrUnsupportedPlatform, ev.Action)
}

func (b *otherBackend) ReleaseButtons(buttons ...string) error {
	if len(buttons) == 0 {
		return nil
	}
	return fmt.Errorf("%w (action=RELEASE_BUTTONS)", ErrUnsupportedPlatform)
}
