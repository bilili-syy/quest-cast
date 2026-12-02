package buildinfo

import (
	"strconv"
	"strings"
)

// Build-time metadata overridable via -ldflags "-X questcast-desktop/internal/buildinfo.Version=...".
var (
	Version          = "1.0.0"
	BuildNumber      = "100"
	Commit           = "dev"
	DefaultUpdateURL = ""
	BuildMode        = "release" // "debug" or "release"
	LicenseName      = "MIT"
	FeedbackURL      = ""
)

// IsDebugBuild reports whether this binary was compiled with BuildMode == "debug".
func IsDebugBuild() bool {
	return strings.EqualFold(strings.TrimSpace(BuildMode), "debug")
}

// BuildNumberInt parses BuildNumber as an integer, defaulting to 0 on invalid input.
func BuildNumberInt() int {
	n, err := strconv.Atoi(strings.TrimSpace(BuildNumber))
	if err != nil || n < 0 {
		return 0
	}
	return n
}
