package protocol

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"math"
)

const (
	DefaultHTTPPort      = 18765
	DefaultDiscoveryPort = 18766
	ProtocolVersion      = 1

	MediaFrameHeaderSize  = 24
	MaxMediaPayloadBytes  = 16 * 1024 * 1024 // 16 MiB safety cap
	MediaFrameMagicString = "QCF1"
)

var MediaFrameMagic = [4]byte{'Q', 'C', 'F', '1'}

// Binary Media Frame constants (must match 03-PROTOCOL-SPEC.md & Android MediaFrameCodec.kt).
const (
	FrameTypeVideo uint8 = 1
	FrameTypeAudio uint8 = 2

	CodecH264 uint8 = 1 // H.264 Annex-B
	CodecJPEG uint8 = 2 // JPEG image frame
	CodecPCM  uint8 = 3 // PCM S16LE audio

	FlagKeyframe uint8 = 0x01 // IDR / Keyframe
	FlagConfig   uint8 = 0x02 // Codec config (SPS/PPS)

	Rotation0   uint8 = 0
	Rotation90  uint8 = 1
	Rotation180 uint8 = 2
	Rotation270 uint8 = 3
)

// Device types and capabilities.
const (
	DeviceTypeQuest = "QUEST"
	DeviceTypePhone = "PHONE"
	DeviceTypeTV    = "TV"
	DeviceTypePC    = "PC"
	DeviceTypeWeb   = "WEB"

	CapCastSend      = "CAST_SEND"
	CapCastReceive   = "CAST_RECEIVE"
	CapRemoteControl = "REMOTE_CONTROL"
	CapAppHandoff    = "APP_HANDOFF"
)

// Discovery message types.
const (
	DiscoveryTypeAnnounce = "ANNOUNCE"
	DiscoveryTypeProbe    = "PROBE"
)

// WebSocket signaling message types.
const (
	MsgHello               = "HELLO"
	MsgAuth                = "AUTH"
	MsgAuthOK              = "AUTH_OK"
	MsgAuthFail            = "AUTH_FAIL"
	MsgStreamStart         = "STREAM_START"
	MsgStreamStop          = "STREAM_STOP"
	MsgRequestKeyframe     = "REQUEST_KEYFRAME"
	MsgStreamMetrics       = "STREAM_METRICS"
	MsgStreamAdjust        = "STREAM_ADJUST"
	MsgControlInput        = "CONTROL_INPUT"
	MsgHandoffLaunchApp    = "HANDOFF_LAUNCH_APP"
	MsgHandoffOpenURL      = "HANDOFF_OPEN_URL"
	MsgHandoffClipboard    = "HANDOFF_CLIPBOARD"
	MsgHandoffFileReceived = "HANDOFF_FILE_RECEIVED"
	MsgAppsList             = "APPS_LIST"
	MsgStatusUpdate         = "STATUS_UPDATE"
	MsgPing                 = "PING"
	MsgPong                 = "PONG"
	MsgFileTransferProgress = "FILE_TRANSFER_PROGRESS"
	MsgPairPending          = "PAIR_PENDING"
	MsgError                = "ERROR"
)

// Stream roles, codecs, and handoff display modes.
const (
	RoleViewer    = "VIEWER"
	RolePublisher = "PUBLISHER"

	CodecNameH264 = "H264"
	CodecNameJPEG = "JPEG"

	DisplayModeMirror           = "MIRROR"
	DisplayModeVirtualSingleApp = "VIRTUAL_SINGLE_APP"
)

// Control actions and mouse buttons.
const (
	ActionTap         = "TAP"
	ActionLongPress   = "LONG_PRESS"
	ActionSwipe       = "SWIPE"
	ActionPointerMove = "POINTER_MOVE"
	ActionPointerDown = "POINTER_DOWN"
	ActionPointerUp   = "POINTER_UP"
	ActionScroll      = "SCROLL"
	ActionKeyEvent    = "KEY_EVENT"
	ActionTextInput   = "TEXT_INPUT"

	ButtonLeft   = "LEFT"
	ButtonRight  = "RIGHT"
	ButtonMiddle = "MIDDLE"
)

var (
	ErrFrameTooShort     = errors.New("protocol: media frame shorter than 24-byte header")
	ErrInvalidMagic      = errors.New("protocol: invalid media frame magic (expected QCF1)")
	ErrInvalidFrameType  = errors.New("protocol: invalid media frame type")
	ErrInvalidCodec      = errors.New("protocol: invalid media codec")
	ErrInvalidRotation   = errors.New("protocol: invalid rotation enum (expected 0..3)")
	ErrPayloadTooLarge   = errors.New("protocol: media payload exceeds maximum allowed size")
	ErrPayloadLenMismatch = errors.New("protocol: media payload length does not match header")
)

// MediaFrame represents a binary audio/video frame with a 24-byte big-endian header.
type MediaFrame struct {
	FrameType   uint8
	Codec       uint8
	Flags       uint8
	RotationDeg uint8
	TimestampUs int64
	Width       uint16
	Height      uint16
	Payload     []byte
}

// IsKeyframe reports whether the keyframe flag (0x01) is set.
func (f MediaFrame) IsKeyframe() bool {
	return f.Flags&FlagKeyframe != 0
}

// IsConfig reports whether the codec config flag (0x02) is set.
func (f MediaFrame) IsConfig() bool {
	return f.Flags&FlagConfig != 0
}

// EncodeMediaFrame serializes a MediaFrame into the exact 24-byte big-endian QCF1 wire format.
func EncodeMediaFrame(f MediaFrame) ([]byte, error) {
	if f.FrameType != FrameTypeVideo && f.FrameType != FrameTypeAudio {
		return nil, fmt.Errorf("%w: %d", ErrInvalidFrameType, f.FrameType)
	}
	if f.Codec != CodecH264 && f.Codec != CodecJPEG && f.Codec != CodecPCM {
		return nil, fmt.Errorf("%w: %d", ErrInvalidCodec, f.Codec)
	}
	if f.RotationDeg > Rotation270 {
		return nil, fmt.Errorf("%w: %d", ErrInvalidRotation, f.RotationDeg)
	}
	if len(f.Payload) > MaxMediaPayloadBytes {
		return nil, fmt.Errorf("%w: %d", ErrPayloadTooLarge, len(f.Payload))
	}

	buf := make([]byte, MediaFrameHeaderSize+len(f.Payload))
	copy(buf[0:4], MediaFrameMagic[:])
	buf[4] = f.FrameType
	buf[5] = f.Codec
	buf[6] = f.Flags
	buf[7] = f.RotationDeg
	binary.BigEndian.PutUint64(buf[8:16], uint64(f.TimestampUs))
	binary.BigEndian.PutUint16(buf[16:18], f.Width)
	binary.BigEndian.PutUint16(buf[18:20], f.Height)
	binary.BigEndian.PutUint32(buf[20:24], uint32(len(f.Payload)))
	copy(buf[24:], f.Payload)
	return buf, nil
}

// MediaFrameHeader holds parsed header metadata from a 24-byte QCF1 binary frame without copying Payload.
type MediaFrameHeader struct {
	FrameType   uint8
	Codec       uint8
	Flags       uint8
	RotationDeg uint8
	TimestampUs int64
	Width       uint16
	Height      uint16
	PayloadLen  uint32
}

// IsKeyframe reports whether the keyframe flag (0x01) is set.
func (h MediaFrameHeader) IsKeyframe() bool {
	return h.Flags&FlagKeyframe != 0
}

// IsConfig reports whether the codec config flag (0x02) is set.
func (h MediaFrameHeader) IsConfig() bool {
	return h.Flags&FlagConfig != 0
}

// ValidateMediaFrameHeader validates a 24-byte big-endian QCF1 binary frame header
// and payload length without allocating or copying Payload.
func ValidateMediaFrameHeader(data []byte) (MediaFrameHeader, error) {
	if len(data) < MediaFrameHeaderSize {
		return MediaFrameHeader{}, ErrFrameTooShort
	}
	if data[0] != MediaFrameMagic[0] ||
		data[1] != MediaFrameMagic[1] ||
		data[2] != MediaFrameMagic[2] ||
		data[3] != MediaFrameMagic[3] {
		return MediaFrameHeader{}, ErrInvalidMagic
	}

	frameType := data[4]
	if frameType != FrameTypeVideo && frameType != FrameTypeAudio {
		return MediaFrameHeader{}, fmt.Errorf("%w: %d", ErrInvalidFrameType, frameType)
	}

	codec := data[5]
	if codec != CodecH264 && codec != CodecJPEG && codec != CodecPCM {
		return MediaFrameHeader{}, fmt.Errorf("%w: %d", ErrInvalidCodec, codec)
	}

	flags := data[6]
	rot := data[7]
	if rot > Rotation270 {
		return MediaFrameHeader{}, fmt.Errorf("%w: %d", ErrInvalidRotation, rot)
	}

	ts := int64(binary.BigEndian.Uint64(data[8:16]))
	width := binary.BigEndian.Uint16(data[16:18])
	height := binary.BigEndian.Uint16(data[18:20])
	payloadLen := binary.BigEndian.Uint32(data[20:24])

	if payloadLen > MaxMediaPayloadBytes {
		return MediaFrameHeader{}, fmt.Errorf("%w: %d", ErrPayloadTooLarge, payloadLen)
	}
	if len(data)-MediaFrameHeaderSize != int(payloadLen) {
		return MediaFrameHeader{}, fmt.Errorf("%w: header=%d actual=%d", ErrPayloadLenMismatch, payloadLen, len(data)-MediaFrameHeaderSize)
	}

	return MediaFrameHeader{
		FrameType:   frameType,
		Codec:       codec,
		Flags:       flags,
		RotationDeg: rot,
		TimestampUs: ts,
		Width:       width,
		Height:      height,
		PayloadLen:  payloadLen,
	}, nil
}

// DecodeMediaFrame parses a 24-byte big-endian QCF1 wire buffer into a MediaFrame.
func DecodeMediaFrame(data []byte) (MediaFrame, error) {
	hdr, err := ValidateMediaFrameHeader(data)
	if err != nil {
		return MediaFrame{}, err
	}

	payload := make([]byte, hdr.PayloadLen)
	copy(payload, data[MediaFrameHeaderSize:])

	return MediaFrame{
		FrameType:   hdr.FrameType,
		Codec:       hdr.Codec,
		Flags:       hdr.Flags,
		RotationDeg: hdr.RotationDeg,
		TimestampUs: hdr.TimestampUs,
		Width:       hdr.Width,
		Height:      hdr.Height,
		Payload:     payload,
	}, nil
}

// DiscoveryPacket is broadcast over UDP 18766 for LAN device discovery.
type DiscoveryPacket struct {
	Type            string   `json:"type"`
	ProtocolVersion int      `json:"protocolVersion"`
	DeviceID        string   `json:"deviceId"`
	DeviceName      string   `json:"deviceName"`
	DeviceType      string   `json:"deviceType"`
	HTTPPort        int      `json:"httpPort"`
	Capabilities    []string `json:"capabilities"`
	Streaming       bool     `json:"streaming"`
	ControlEnabled  bool     `json:"controlEnabled"`
	TimestampMs     int64    `json:"timestampMs"`
}

// PeerInfo represents a discovered LAN peer including its resolved IP and last-seen timestamp.
type PeerInfo struct {
	DeviceID        string   `json:"deviceId"`
	DeviceName      string   `json:"deviceName"`
	DeviceType      string   `json:"deviceType"`
	IP              string   `json:"ip"`
	HTTPPort        int      `json:"httpPort"`
	ProtocolVersion int      `json:"protocolVersion"`
	Capabilities    []string `json:"capabilities"`
	Streaming       bool     `json:"streaming"`
	ControlEnabled  bool     `json:"controlEnabled"`
	LastSeenMs      int64    `json:"lastSeenMs"`
}

// PairRequest is sent to POST /api/pair/request.
type PairRequest struct {
	Mode                   string `json:"mode,omitempty"`
	ClientID               string `json:"clientId"`
	ClientName             string `json:"clientName"`
	ClientType             string `json:"clientType"`
	ClientPort             int    `json:"clientPort,omitempty"`
	PIN                    string `json:"pin"`
	WantControl            bool   `json:"wantControl,omitempty"`
	ReciprocalDeviceSecret string `json:"reciprocalDeviceSecret,omitempty"`
}

// PairResponse is returned from POST /api/pair/request and POST /api/pair/auth-device.
type PairResponse struct {
	OK           bool     `json:"ok"`
	SessionToken string   `json:"sessionToken,omitempty"`
	DeviceSecret string   `json:"deviceSecret,omitempty"`
	DeviceID     string   `json:"deviceId,omitempty"`
	DeviceName   string   `json:"deviceName,omitempty"`
	DeviceType   string   `json:"deviceType,omitempty"`
	ExpiresAtMs  int64    `json:"expiresAtMs,omitempty"`
	Permissions  []string `json:"permissions,omitempty"`
	Code         string   `json:"code,omitempty"`
	Error        string   `json:"error,omitempty"`
	RateLimited  bool     `json:"rateLimited,omitempty"`
	RetryAfterMs int64    `json:"retryAfterMs,omitempty"`
	RequestID    string   `json:"requestId,omitempty"`
}

// DeviceAuthRequest is sent to POST /api/pair/auth-device for silent long-term credential renewal.
type DeviceAuthRequest struct {
	DeviceID     string `json:"deviceId"`
	ClientID     string `json:"clientId,omitempty"`
	DeviceSecret string `json:"deviceSecret"`
	ClientName   string `json:"clientName,omitempty"`
	ClientType   string `json:"clientType,omitempty"`
	WantControl  bool   `json:"wantControl,omitempty"`
}

// WsEnvelope is the common JSON wrapper for all WebSocket text messages.
type WsEnvelope struct {
	Type      string          `json:"type"`
	RequestID string          `json:"requestId,omitempty"`
	Token     string          `json:"token,omitempty"`
	Payload   json.RawMessage `json:"payload,omitempty"`
}

// StreamStartPayload negotiates stream publishing or viewing over WebSocket.
type StreamStartPayload struct {
	Role                string `json:"role"`
	Codec               string `json:"codec"`
	Width               int    `json:"width"`
	Height              int    `json:"height"`
	FPS                 int    `json:"fps"`
	BitrateKbps         int    `json:"bitrateKbps"`
	Audio               bool   `json:"audio"`
	DisplayMode         string `json:"displayMode"`
	SourceDeviceName    string `json:"sourceDeviceName,omitempty"`
	EncoderName         string `json:"encoderName,omitempty"`
	ControlEnabled      *bool  `json:"controlEnabled,omitempty"`
	AccessibilityActive *bool  `json:"accessibilityActive,omitempty"`
}

// ControlInputPayload represents a normalized remote pointer, scroll, key, or text input event.
type ControlInputPayload struct {
	Action     string  `json:"action"`
	NX         float64 `json:"nx"`
	NY         float64 `json:"ny"`
	NX2        float64 `json:"nx2"`
	NY2        float64 `json:"ny2"`
	DurationMs int     `json:"durationMs"`
	Button     string  `json:"button"`
	DeltaX     float64 `json:"deltaX"`
	DeltaY     float64 `json:"deltaY"`
	KeyCode    string  `json:"keyCode"`
	Text       string  `json:"text"`
}

// HandoffLaunchAppPayload launches an app on the target device.
type HandoffLaunchAppPayload struct {
	PackageName   string `json:"packageName"`
	AppName       string `json:"appName"`
	AutoStartCast bool   `json:"autoStartCast"`
	DisplayMode   string `json:"displayMode"`
}

// HandoffOpenUrlPayload opens an http/https URL on the target device.
type HandoffOpenUrlPayload struct {
	URL   string `json:"url"`
	Title string `json:"title"`
}

// HandoffClipboardPayload synchronizes clipboard text between devices.
type HandoffClipboardPayload struct {
	Text         string `json:"text"`
	SourceDevice string `json:"sourceDevice"`
}

// AppEntry describes a launchable app or shortcut exposed via GET /api/apps.
type AppEntry struct {
	PackageName string `json:"packageName"`
	AppName     string `json:"appName"`
	Category    string `json:"category,omitempty"`
	URL         string `json:"url,omitempty"`
	Icon        string `json:"icon,omitempty"`
}

// StreamMetricsPayload carries periodic viewer stream health telemetry (v1.1).
type StreamMetricsPayload struct {
	FPS           float64 `json:"fps"`
	RTTMs         int     `json:"rttMs"`
	DroppedFrames int     `json:"droppedFrames"`
	QueueDepth    int     `json:"queueDepth"`
}

// StreamAdjustPayload carries adaptive bitrate adjustment commands (v1.1).
type StreamAdjustPayload struct {
	TargetBitrateKbps int    `json:"targetBitrateKbps"`
	Reason            string `json:"reason"`
}

// FileTransferEntry describes a file or APK transferred over the LAN (v1.1).
type FileTransferEntry struct {
	FileID       string `json:"fileId"`
	FileName     string `json:"fileName"`
	SizeBytes    int64  `json:"sizeBytes"`
	SHA256       string `json:"sha256"`
	IsAPK        bool   `json:"isApk"`
	SourceDevice string `json:"sourceDevice,omitempty"`
	ReceivedAtMs int64  `json:"receivedAtMs"`
	SavedPath    string `json:"savedPath,omitempty"`
}

// FileTransferProgressPayload reports real-time file upload/receive progress over WebSocket.
type FileTransferProgressPayload struct {
	FileID        string `json:"fileId,omitempty"`
	FileName      string `json:"fileName"`
	SourceDevice  string `json:"sourceDevice,omitempty"`
	Status        string `json:"status"` // "STARTED" | "PROGRESS" | "COMPLETED" | "FAILED"
	ReceivedBytes int64  `json:"receivedBytes"`
	TotalBytes    int64  `json:"totalBytes"`
	SavedPath     string `json:"savedPath,omitempty"`
	Error         string `json:"error,omitempty"`
}

// ClampNormalized clamps a normalized coordinate into [0.0, 1.0]. NaN maps to 0.0.
func ClampNormalized(v float64) float64 {
	if math.IsNaN(v) || v < 0.0 {
		return 0.0
	}
	if v > 1.0 {
		return 1.0
	}
	return v
}

// ApplyRotation transforms normalized viewport coordinates (nx, ny) according to rotationDeg (0..3).
func ApplyRotation(nx, ny float64, rotationDeg uint8) (float64, float64) {
	cx := ClampNormalized(nx)
	cy := ClampNormalized(ny)
	switch rotationDeg % 4 {
	case Rotation90:
		return cy, 1.0 - cx
	case Rotation180:
		return 1.0 - cx, 1.0 - cy
	case Rotation270:
		return 1.0 - cy, cx
	default:
		return cx, cy
	}
}

// NormalizedToScreen maps normalized [0,1] coordinates to integer pixel coordinates within [0, width-1] x [0, height-1].
func NormalizedToScreen(nx, ny float64, width, height int, rotationDeg uint8) (int, int) {
	if width <= 0 || height <= 0 {
		return 0, 0
	}
	rx, ry := ApplyRotation(nx, ny, rotationDeg)
	x := int(math.Round(rx * float64(width-1)))
	y := int(math.Round(ry * float64(height-1)))
	if x < 0 {
		x = 0
	} else if x >= width {
		x = width - 1
	}
	if y < 0 {
		y = 0
	} else if y >= height {
		y = height - 1
	}
	return x, y
}

// NormalizedToAbsoluteWin32 maps normalized [0,1] coordinates to Win32 SendInput absolute coordinates [0, 65535].
func NormalizedToAbsoluteWin32(nx, ny float64) (int32, int32) {
	cx := ClampNormalized(nx)
	cy := ClampNormalized(ny)
	x := int32(math.Round(cx * 65535.0))
	y := int32(math.Round(cy * 65535.0))
	return x, y
}
