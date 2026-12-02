package protocol

import (
	"bytes"
	"encoding/json"
	"errors"
	"math"
	"testing"
	"time"
)

func TestMediaFrameExactWireVector(t *testing.T) {
	payload := []byte{0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xE0, 0x1F}
	frame := MediaFrame{
		FrameType:   FrameTypeVideo,
		Codec:       CodecH264,
		Flags:       FlagConfig | FlagKeyframe,
		RotationDeg: Rotation90,
		TimestampUs: 0x0000000102030405,
		Width:       1920, // 0x0780
		Height:      1080, // 0x0438
		Payload:     payload,
	}

	encoded, err := EncodeMediaFrame(frame)
	if err != nil {
		t.Fatalf("EncodeMediaFrame failed: %v", err)
	}

	wantHeader := []byte{
		'Q', 'C', 'F', '1', // 0..3 magic
		0x01,                   // 4 frameType = VIDEO
		0x01,                   // 5 codec = H264
		0x03,                   // 6 flags = KEYFRAME | CONFIG
		0x01,                   // 7 rotation = 90 deg
		0x00, 0x00, 0x00, 0x01, // 8..11 timestampUs high
		0x02, 0x03, 0x04, 0x05, // 12..15 timestampUs low
		0x07, 0x80, // 16..17 width = 1920
		0x04, 0x38, // 18..19 height = 1080
		0x00, 0x00, 0x00, 0x08, // 20..23 payloadLen = 8
	}

	if len(encoded) != MediaFrameHeaderSize+len(payload) {
		t.Fatalf("encoded length = %d, want %d", len(encoded), MediaFrameHeaderSize+len(payload))
	}
	if !bytes.Equal(encoded[:24], wantHeader) {
		t.Fatalf("header mismatch:\n got: %x\nwant: %x", encoded[:24], wantHeader)
	}
	if !bytes.Equal(encoded[24:], payload) {
		t.Fatalf("payload mismatch:\n got: %x\nwant: %x", encoded[24:], payload)
	}

	decoded, err := DecodeMediaFrame(encoded)
	if err != nil {
		t.Fatalf("DecodeMediaFrame failed: %v", err)
	}
	if decoded.FrameType != frame.FrameType ||
		decoded.Codec != frame.Codec ||
		decoded.Flags != frame.Flags ||
		decoded.RotationDeg != frame.RotationDeg ||
		decoded.TimestampUs != frame.TimestampUs ||
		decoded.Width != frame.Width ||
		decoded.Height != frame.Height ||
		!bytes.Equal(decoded.Payload, frame.Payload) {
		t.Fatalf("decoded frame mismatch: got %+v, want %+v", decoded, frame)
	}
	if !decoded.IsKeyframe() || !decoded.IsConfig() {
		t.Fatalf("expected IsKeyframe && IsConfig to be true")
	}
}

func TestMediaFrameAudioAndJPEG(t *testing.T) {
	audio := MediaFrame{
		FrameType:   FrameTypeAudio,
		Codec:       CodecPCM,
		Flags:       0,
		RotationDeg: Rotation0,
		TimestampUs: 123456789,
		Width:       480, // 48000 / 100
		Height:      2,   // stereo
		Payload:     []byte{1, 2, 3, 4},
	}
	b, err := EncodeMediaFrame(audio)
	if err != nil {
		t.Fatalf("encode audio failed: %v", err)
	}
	got, err := DecodeMediaFrame(b)
	if err != nil {
		t.Fatalf("decode audio failed: %v", err)
	}
	if got.Width != 480 || got.Height != 2 || got.Codec != CodecPCM {
		t.Fatalf("unexpected audio frame: %+v", got)
	}

	jpegFrame := MediaFrame{
		FrameType:   FrameTypeVideo,
		Codec:       CodecJPEG,
		Flags:       FlagKeyframe,
		RotationDeg: Rotation270,
		TimestampUs: 999,
		Width:       1280,
		Height:      720,
		Payload:     []byte{0xFF, 0xD8, 0xFF, 0xD9},
	}
	jb, err := EncodeMediaFrame(jpegFrame)
	if err != nil {
		t.Fatalf("encode jpeg failed: %v", err)
	}
	jgot, err := DecodeMediaFrame(jb)
	if err != nil {
		t.Fatalf("decode jpeg failed: %v", err)
	}
	if jgot.Codec != CodecJPEG || jgot.RotationDeg != Rotation270 || !bytes.Equal(jgot.Payload, jpegFrame.Payload) {
		t.Fatalf("unexpected jpeg frame: %+v", jgot)
	}
}

func TestMediaFrameErrors(t *testing.T) {
	if _, err := DecodeMediaFrame([]byte("short")); !errors.Is(err, ErrFrameTooShort) {
		t.Fatalf("expected ErrFrameTooShort, got %v", err)
	}

	badMagic := make([]byte, 24)
	copy(badMagic, "BAD!")
	if _, err := DecodeMediaFrame(badMagic); !errors.Is(err, ErrInvalidMagic) {
		t.Fatalf("expected ErrInvalidMagic, got %v", err)
	}

	valid, _ := EncodeMediaFrame(MediaFrame{
		FrameType: FrameTypeVideo,
		Codec:     CodecJPEG,
		Payload:   []byte{1, 2, 3},
	})
	if _, err := DecodeMediaFrame(valid[:len(valid)-1]); !errors.Is(err, ErrPayloadLenMismatch) {
		t.Fatalf("expected ErrPayloadLenMismatch, got %v", err)
	}

	if _, err := EncodeMediaFrame(MediaFrame{FrameType: 9, Codec: CodecH264}); !errors.Is(err, ErrInvalidFrameType) {
		t.Fatalf("expected ErrInvalidFrameType, got %v", err)
	}
	if _, err := EncodeMediaFrame(MediaFrame{FrameType: FrameTypeVideo, Codec: 9}); !errors.Is(err, ErrInvalidCodec) {
		t.Fatalf("expected ErrInvalidCodec, got %v", err)
	}
	if _, err := EncodeMediaFrame(MediaFrame{FrameType: FrameTypeVideo, Codec: CodecH264, RotationDeg: 4}); !errors.Is(err, ErrInvalidRotation) {
		t.Fatalf("expected ErrInvalidRotation, got %v", err)
	}
}

func TestValidateMediaFrameHeaderZeroCopy(t *testing.T) {
	encoded, err := EncodeMediaFrame(MediaFrame{
		FrameType:   FrameTypeVideo,
		Codec:       CodecH264,
		Flags:       FlagKeyframe,
		RotationDeg: Rotation180,
		TimestampUs: 987654321,
		Width:       1920,
		Height:      1080,
		Payload:     []byte{0, 0, 0, 1, 0x65, 0x88},
	})
	if err != nil {
		t.Fatalf("EncodeMediaFrame failed: %v", err)
	}

	hdr, err := ValidateMediaFrameHeader(encoded)
	if err != nil {
		t.Fatalf("ValidateMediaFrameHeader failed: %v", err)
	}
	if hdr.FrameType != FrameTypeVideo || hdr.Codec != CodecH264 || !hdr.IsKeyframe() || hdr.IsConfig() ||
		hdr.RotationDeg != Rotation180 || hdr.TimestampUs != 987654321 ||
		hdr.Width != 1920 || hdr.Height != 1080 || hdr.PayloadLen != 6 {
		t.Fatalf("unexpected header: %+v", hdr)
	}

	if _, err := ValidateMediaFrameHeader(encoded[:len(encoded)-1]); !errors.Is(err, ErrPayloadLenMismatch) {
		t.Fatalf("expected ErrPayloadLenMismatch, got %v", err)
	}
}

func TestCoordinateHelpers(t *testing.T) {
	if got := ClampNormalized(-0.5); got != 0 {
		t.Fatalf("ClampNormalized(-0.5) = %v, want 0", got)
	}
	if got := ClampNormalized(1.5); got != 1 {
		t.Fatalf("ClampNormalized(1.5) = %v, want 1", got)
	}
	if got := ClampNormalized(math.NaN()); got != 0 {
		t.Fatalf("ClampNormalized(NaN) = %v, want 0", got)
	}

	x, y := NormalizedToScreen(0.5, 0.25, 1001, 2001, Rotation0)
	if x != 500 || y != 500 {
		t.Fatalf("NormalizedToScreen rot0 = (%d,%d), want (500,500)", x, y)
	}
	rx, ry := NormalizedToScreen(0.0, 0.0, 100, 100, Rotation180)
	if rx != 99 || ry != 99 {
		t.Fatalf("NormalizedToScreen rot180 = (%d,%d), want (99,99)", rx, ry)
	}

	wx, wy := NormalizedToAbsoluteWin32(1.0, 0.5)
	if wx != 65535 || wy != 32768 {
		t.Fatalf("NormalizedToAbsoluteWin32 = (%d,%d), want (65535,32768)", wx, wy)
	}
}

func TestJSONRoundTrip(t *testing.T) {
	pkt := DiscoveryPacket{
		Type:            DiscoveryTypeAnnounce,
		ProtocolVersion: ProtocolVersion,
		DeviceID:        "quest-3-abc",
		DeviceName:      "客厅 Quest 3",
		DeviceType:      DeviceTypeQuest,
		HTTPPort:        DefaultHTTPPort,
		Capabilities:    []string{CapCastSend, CapRemoteControl},
		Streaming:       true,
		ControlEnabled:  true,
		TimestampMs:     1732690000000,
	}
	raw, err := json.Marshal(pkt)
	if err != nil {
		t.Fatalf("marshal discovery packet: %v", err)
	}
	var got DiscoveryPacket
	if err := json.Unmarshal(raw, &got); err != nil {
		t.Fatalf("unmarshal discovery packet: %v", err)
	}
	if got.DeviceID != pkt.DeviceID || got.DeviceName != pkt.DeviceName || !got.Streaming {
		t.Fatalf("roundtrip mismatch: %+v", got)
	}

	// v1.1 payload roundtrips
	metrics := StreamMetricsPayload{FPS: 59.5, RTTMs: 18, DroppedFrames: 1, QueueDepth: 2}
	rawM, err := json.Marshal(metrics)
	if err != nil {
		t.Fatalf("marshal metrics: %v", err)
	}
	var gotM StreamMetricsPayload
	if err := json.Unmarshal(rawM, &gotM); err != nil || gotM != metrics {
		t.Fatalf("metrics roundtrip mismatch: got=%+v err=%v", gotM, err)
	}

	adj := StreamAdjustPayload{TargetBitrateKbps: 4500, Reason: "moderate_congestion"}
	rawA, err := json.Marshal(adj)
	if err != nil {
		t.Fatalf("marshal adjust: %v", err)
	}
	var gotA StreamAdjustPayload
	if err := json.Unmarshal(rawA, &gotA); err != nil || gotA != adj {
		t.Fatalf("adjust roundtrip mismatch: got=%+v err=%v", gotA, err)
	}

	fe := FileTransferEntry{
		FileID:       "f_1732700000_a1b2",
		FileName:     "BeatSaber_Mod.apk",
		SizeBytes:    42819402,
		SHA256:       "e3b0c442",
		IsAPK:        true,
		SourceDevice: "我的电脑",
		ReceivedAtMs: 1732700000123,
	}
	rawF, err := json.Marshal(fe)
	if err != nil {
		t.Fatalf("marshal file entry: %v", err)
	}
	var gotF FileTransferEntry
	if err := json.Unmarshal(rawF, &gotF); err != nil || gotF != fe {
		t.Fatalf("file entry roundtrip mismatch: got=%+v err=%v", gotF, err)
	}
}

func TestAdaptiveBitrateControllerHysteresisAndBounds(t *testing.T) {
	now := time.Date(2026, 11, 27, 10, 0, 0, 0, time.UTC)
	abr := NewAdaptiveBitrateController(6000)
	abr.SetClock(func() time.Time { return now })

	if abr.CurrentBitrateKbps() != 6000 {
		t.Fatalf("initial bitrate = %d, want 6000", abr.CurrentBitrateKbps())
	}

	// Severe congestion triggers ramp-down immediately
	adj, changed := abr.Evaluate(StreamMetricsPayload{FPS: 24, RTTMs: 220, DroppedFrames: 6, QueueDepth: 9})
	if !changed || adj.TargetBitrateKbps >= 6000 || adj.TargetBitrateKbps < ABRMinBitrateKbps {
		t.Fatalf("expected severe congestion ramp-down, got changed=%v adj=%+v", changed, adj)
	}
	afterFirstDrop := adj.TargetBitrateKbps

	// Immediate second congestion within downCooldown is suppressed by hysteresis
	now = now.Add(500 * time.Millisecond)
	if _, changed := abr.Evaluate(StreamMetricsPayload{DroppedFrames: 8, QueueDepth: 10}); changed {
		t.Fatalf("expected cooldown to suppress rapid back-to-back downscale")
	}

	// After cooldown elapses, repeated congestion clamps at ABRMinBitrateKbps (1500)
	for i := 0; i < 12; i++ {
		now = now.Add(3 * time.Second)
		abr.Evaluate(StreamMetricsPayload{DroppedFrames: 8, QueueDepth: 10, RTTMs: 250})
	}
	if abr.CurrentBitrateKbps() != ABRMinBitrateKbps {
		t.Fatalf("expected floor clamp %d, got %d (afterFirstDrop=%d)", ABRMinBitrateKbps, abr.CurrentBitrateKbps(), afterFirstDrop)
	}

	// Healthy samples require consecutive stability + upCooldown before ramping up
	now = now.Add(2 * time.Second)
	if _, changed := abr.Evaluate(StreamMetricsPayload{FPS: 30, RTTMs: 12, DroppedFrames: 0, QueueDepth: 0}); changed {
		t.Fatalf("first healthy sample should not ramp up yet")
	}
	now = now.Add(2 * time.Second) // only 4s since last adjust (< 5s upCooldown)
	if _, changed := abr.Evaluate(StreamMetricsPayload{FPS: 30, RTTMs: 12, DroppedFrames: 0, QueueDepth: 0}); changed {
		t.Fatalf("expected upCooldown to suppress early recovery")
	}
	now = now.Add(3 * time.Second) // > 5s since last adjust and stableCount >= 2
	adjUp, changed := abr.Evaluate(StreamMetricsPayload{FPS: 30, RTTMs: 10, DroppedFrames: 0, QueueDepth: 0})
	if !changed || adjUp.TargetBitrateKbps <= ABRMinBitrateKbps || adjUp.Reason != "network_recovery" {
		t.Fatalf("expected recovery ramp-up, got changed=%v adj=%+v", changed, adjUp)
	}

	// Repeated healthy cycles clamp at ABRMaxBitrateKbps (12000)
	for i := 0; i < 40; i++ {
		now = now.Add(6 * time.Second)
		abr.Evaluate(StreamMetricsPayload{FPS: 60, RTTMs: 8, DroppedFrames: 0, QueueDepth: 0})
	}
	if abr.CurrentBitrateKbps() != ABRMaxBitrateKbps {
		t.Fatalf("expected ceiling clamp %d, got %d", ABRMaxBitrateKbps, abr.CurrentBitrateKbps())
	}
}
