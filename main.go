// Command adbx drives a real Android device for AI agents: text snapshots with refs, taps,
// scrolls, text input and keys, through a dex server run by app_process. See README.md.
package main

import (
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"
)

// version is set at build time with -ldflags "-X main.version=..."; scripts/build.sh does it.
var version = "dev"

const commandTimeout = 30 * time.Second

// wait polls up to maxWaitTimeout, then may wait up to 5 s more for a stable screen: together
// they stay inside commandTimeout. The server enforces the same limit.
const (
	defaultWaitTimeout = 10 * time.Second
	maxWaitTimeout     = 20 * time.Second
)

// maxGesture bounds a press or a move: hold plus move plus the stable wait stay inside
// commandTimeout. The server enforces the same limit.
const maxGesture = 10 * time.Second

// scroll --until and --to-end swipe at most --max times (default 10). Each swipe allowed past 10
// adds perExtraSwipe to the command's time limit; the server's budget grows the same way.
const (
	defaultMaxSwipes = 10
	maxMaxSwipes     = 50
	perExtraSwipe    = 2 * time.Second
)

const usageText = `usage: adbx [-s SERIAL] <command> [args]

commands:
  open [--idle 10m]              push and start the server (reuse it if already running)
  snapshot [--full] [--all]      print the screen as text; elements get @refs; --all also
                                 prints system layers (status bar, banners, system overlays)
  tap [--long | --hold D] TARGET | X Y
                                 tap an element or a point, then print what changed; --long
                                 holds 1s, --hold holds D
  scroll [TARGET] DIR [--until SEL | --to-end] [--max 10]
                                 swipe inside an element (or the screen) toward DIR: up, down,
                                 left or right; --until repeats until SEL is on screen, --to-end
                                 until the content stops moving, at most --max swipes (1 to 50)
  swipe X1 Y1 X2 Y2 [--duration 300ms] [--hold 0s]
                                 move one finger between two points
  drag SRC DST [--hold 1s] [--duration 1s]
                                 press SRC, hold, move onto DST and release (SRC, DST: TARGET)
  pinch [TARGET] in|out          two fingers on an element (or the screen): out spreads them
                                 (zoom in), in brings them together (zoom out)
  fill TARGET TEXT               replace the text of an input ("" clears it)
  wait [--gone] [--timeout 10s] SEL | wait --gone [--timeout 10s] @ref
                                 wait until SEL is on screen (--gone: until it is not, or until
                                 the element @ref names is gone), then print what changed
  key back|enter|home            press a key, then print what changed
  keyboard [hide]                print whether the keyboard is shown; hide closes it (back is
                                 pressed only while a keyboard is up)
  screenshot [--refs] FILE       save the screen as .png or .jpg; --refs draws the @refs on it
                                 and prints the snapshot
  close                          stop the server and release UiAutomation
  doctor                         check adb, the device and UiAutomation, one line each
  version                        print the adbx version and the embedded dex sha256

TARGET: @ref from the last output, or SEL
SEL: text=TEXT (text, description or one " | " part of a merged item equals TEXT),
     text~=TEXT (contains TEXT), id=NAME (resource id, as shown after #)

device: -s SERIAL, else $ANDROID_SERIAL, else the only connected device`

type cliError struct {
	code       string
	message    string
	dispatched bool
}

func (e *cliError) Error() string { return e.code + ": " + e.message }

type limitKey struct{}

// withLimit bounds a command and records the bound for its timeout message.
func withLimit(limit time.Duration) (context.Context, context.CancelFunc) {
	ctx, cancel := context.WithTimeout(context.Background(), limit)
	return context.WithValue(ctx, limitKey{}, limit), cancel
}

func timeoutError(ctx context.Context) *cliError {
	msg := "no response in time"
	if limit, ok := ctx.Value(limitKey{}).(time.Duration); ok {
		msg = fmt.Sprintf("no response within %s", limit)
	}
	return &cliError{code: "timeout", message: msg}
}

// usageError means the command line itself is wrong: exit code 2.
type usageError struct{ msg string }

func (e *usageError) Error() string { return e.msg }

func main() {
	os.Exit(run(os.Args[1:]))
}

func run(args []string) int {
	err := dispatch(args)
	if err == nil {
		return 0
	}
	var ue *usageError
	if errors.As(err, &ue) {
		fmt.Fprintln(os.Stderr, "error: "+ue.msg)
		fmt.Fprintln(os.Stderr, usageText)
		return 2
	}
	var ce *cliError
	if !errors.As(err, &ce) {
		ce = &cliError{code: "internal", message: err.Error()}
	}
	msg := "error " + ce.code + ": " + ce.message
	if ce.dispatched {
		msg += " (the action may have run; run snapshot before retrying)"
	}
	fmt.Fprintln(os.Stderr, msg)
	return 1
}

// isAction tells, by protocol cmd, which requests inject input or set text.
func isAction(cmd string) bool {
	switch cmd {
	case "tap", "scroll", "fill", "key", "swipe", "pinch", "hide_keyboard":
		return true
	}
	return false
}

// dispatch runs one command.
func dispatch(args []string) error {
	var serial string
	if len(args) >= 1 && args[0] == "-s" {
		if len(args) < 2 {
			return &usageError{msg: "-s needs a serial"}
		}
		if args[1] == "" {
			return &usageError{msg: "-s needs a non-empty serial"}
		}
		serial, args = args[1], args[2:]
	}
	if len(args) == 0 {
		return &usageError{msg: "missing command"}
	}
	cmd, rest := args[0], args[1:]
	switch cmd {
	case "-h", "--help", "help":
		fmt.Println(usageText)
		return nil
	case "version", "--version":
		if len(rest) != 0 {
			return &usageError{msg: "version takes no arguments"}
		}
		fmt.Printf("adbx %s (%s/%s, %s)\ndex sha256 %s\n", version, runtime.GOOS, runtime.GOARCH, runtime.Version(), serverSHA)
		return nil
	case "doctor":
		// Doctor reports a missing adb server or device as a check line, so it resolves the
		// device itself.
		if len(rest) != 0 {
			return &usageError{msg: "doctor takes no arguments"}
		}
		ctx, cancel := withLimit(commandTimeout)
		defer cancel()
		return cmdDoctor(ctx, serial)
	}
	run, limit, err := parse(cmd, rest)
	if err != nil {
		return err
	}
	ctx, cancel := withLimit(limit)
	defer cancel()
	d, err := resolveDevice(ctx, serial)
	if err != nil {
		return err
	}
	return run(ctx, d)
}

type runner func(ctx context.Context, d *device) error

// parse validates the arguments before anything touches adb, and says how long the command may
// take: commandTimeout, longer only for scroll --max past the default.
func parse(cmd string, args []string) (runner, time.Duration, error) {
	if cmd == "scroll" {
		req, err := scrollRequest(args)
		if err != nil {
			return nil, 0, err
		}
		return send(req), scrollLimit(req), nil
	}
	run, err := parseCommand(cmd, args)
	return run, commandTimeout, err
}

// scrollLimit is commandTimeout plus perExtraSwipe for each swipe --max allows past the default.
func scrollLimit(req map[string]any) time.Duration {
	n, ok := req["max_swipes"].(int)
	if !ok || n <= defaultMaxSwipes {
		return commandTimeout
	}
	return commandTimeout + time.Duration(n-defaultMaxSwipes)*perExtraSwipe
}

// parseCommand parses every command but scroll, which parse handles for its time limit.
func parseCommand(cmd string, args []string) (runner, error) {
	switch cmd {
	case "open":
		idle := 600
		pos, err := flagSpec{values: map[string]func(string) error{"--idle": func(value string) error {
			d, err := time.ParseDuration(value)
			if err != nil || d < 0 || d%time.Second != 0 {
				return &usageError{msg: "--idle needs a whole number of seconds like 10m, 90s or 0"}
			}
			if d/time.Second > math.MaxInt32 {
				return &usageError{msg: fmt.Sprintf("--idle is at most %ds", math.MaxInt32)}
			}
			idle = int(d / time.Second)
			return nil
		}}}.split(args)
		if err != nil {
			return nil, err
		}
		if len(pos) != 0 {
			return nil, &usageError{msg: "open takes no arguments"}
		}
		return func(ctx context.Context, d *device) error { return cmdOpen(ctx, d, idle) }, nil
	case "close":
		if len(args) != 0 {
			return nil, &usageError{msg: "close takes no arguments"}
		}
		return cmdClose, nil
	case "snapshot":
		full, all := false, false
		pos, err := flagSpec{bools: map[string]*bool{"--full": &full, "--all": &all}}.split(args)
		if err != nil {
			return nil, err
		}
		if len(pos) != 0 {
			return nil, &usageError{msg: "snapshot takes no arguments"}
		}
		req := map[string]any{"cmd": "snapshot"}
		if all {
			req["all"] = true
		}
		return func(ctx context.Context, d *device) error { return request(ctx, d, req, full) }, nil
	case "tap":
		return sendReq(tapRequest(args))
	case "swipe":
		return sendReq(swipeRequest(args))
	case "drag":
		return sendReq(dragRequest(args))
	case "pinch":
		return sendReq(pinchRequest(args))
	case "keyboard":
		switch {
		case len(args) == 0:
			return cmdKeyboard, nil
		case len(args) == 1 && args[0] == "hide":
			return send(map[string]any{"cmd": "hide_keyboard"}), nil
		}
		return nil, &usageError{msg: "keyboard takes nothing or hide"}
	case "screenshot":
		return parseScreenshot(args)
	case "fill":
		// No flag parsing: the text may start with "--".
		if len(args) != 2 {
			return nil, &usageError{msg: `fill needs TARGET and TEXT (use "" to clear)`}
		}
		req := map[string]any{"cmd": "fill", "text": args[1]}
		if err := parseTarget(args[0], req); err != nil {
			return nil, err
		}
		return send(req), nil
	case "wait":
		return sendReq(waitRequest(args))
	case "key":
		if len(args) != 1 || (args[0] != "back" && args[0] != "enter" && args[0] != "home") {
			return nil, &usageError{msg: "key needs back, enter or home"}
		}
		return send(map[string]any{"cmd": "key", "key": args[0]}), nil
	default:
		return nil, &usageError{msg: "unknown command " + strconv.Quote(cmd)}
	}
}

// longPress is what --long holds: above the default long-press timeout (400 ms) and the
// "medium" accessibility setting.
const longPress = 1000

func tapRequest(args []string) (map[string]any, error) {
	long := false
	hold := 0 // 0: not given; --hold is at least 1ms
	pos, err := flagSpec{
		bools:  map[string]*bool{"--long": &long},
		values: map[string]func(string) error{"--hold": durationFlag("--hold", time.Millisecond, maxGesture, &hold)},
	}.split(args)
	if err != nil {
		return nil, err
	}
	if long && hold != 0 {
		return nil, &usageError{msg: "give --long or --hold, not both"}
	}
	req := map[string]any{"cmd": "tap"}
	if long {
		hold = longPress
	}
	if hold != 0 {
		req["hold_ms"] = hold
	}
	switch len(pos) {
	case 1:
		if err := parseTarget(pos[0], req); err != nil {
			return nil, err
		}
	case 2:
		x, errX := strconv.Atoi(pos[0])
		y, errY := strconv.Atoi(pos[1])
		if errX != nil || errY != nil || x < 0 || y < 0 {
			return nil, &usageError{msg: "tap needs TARGET or two non-negative integers X Y"}
		}
		req["x"], req["y"] = x, y
	default:
		return nil, &usageError{msg: "tap needs TARGET or X Y"}
	}
	return req, nil
}

func scrollRequest(args []string) (map[string]any, error) {
	req := map[string]any{"cmd": "scroll"}
	toEnd := false
	pos, err := flagSpec{
		bools: map[string]*bool{"--to-end": &toEnd},
		values: map[string]func(string) error{
			"--until": func(value string) error {
				sel, ok := parseSelector(value)
				if !ok {
					return &usageError{msg: "--until needs " + selectorSyntax + ", got " + strconv.Quote(value)}
				}
				req["until"] = sel
				return nil
			},
			"--max": func(value string) error {
				n, err := strconv.Atoi(value)
				if err != nil || n < 1 || n > maxMaxSwipes {
					return &usageError{msg: fmt.Sprintf("--max needs a number of swipes from 1 to %d", maxMaxSwipes)}
				}
				req["max_swipes"] = n
				return nil
			},
		},
	}.split(args)
	if err != nil {
		return nil, err
	}
	_, until := req["until"]
	if toEnd {
		if until {
			return nil, &usageError{msg: "give --until or --to-end, not both"}
		}
		req["to_end"] = true
	}
	if _, max := req["max_swipes"]; max && !until && !toEnd {
		return nil, &usageError{msg: "--max needs --until or --to-end"}
	}
	switch len(pos) {
	case 1:
	case 2:
		if err := parseTarget(pos[0], req); err != nil {
			return nil, err
		}
		pos = pos[1:]
	default:
		return nil, &usageError{msg: "scroll needs [TARGET] up|down|left|right"}
	}
	switch pos[0] {
	case "up", "down", "left", "right":
		req["dir"] = pos[0]
	default:
		return nil, &usageError{msg: "scroll direction must be up, down, left or right"}
	}
	return req, nil
}

func swipeRequest(args []string) (map[string]any, error) {
	duration, hold := 300, 0
	pos, err := flagSpec{values: map[string]func(string) error{
		"--duration": durationFlag("--duration", time.Millisecond, maxGesture, &duration),
		"--hold":     durationFlag("--hold", 0, maxGesture, &hold),
	}}.split(args)
	if err != nil {
		return nil, err
	}
	if len(pos) != 4 {
		return nil, &usageError{msg: "swipe needs X1 Y1 X2 Y2"}
	}
	var xy [4]int
	for i, s := range pos {
		n, err := strconv.Atoi(s)
		if err != nil || n < 0 {
			return nil, &usageError{msg: "swipe needs four non-negative integers X1 Y1 X2 Y2"}
		}
		xy[i] = n
	}
	return map[string]any{
		"cmd": "swipe", "hold_ms": hold, "duration_ms": duration,
		"from": map[string]any{"x": xy[0], "y": xy[1]}, "to": map[string]any{"x": xy[2], "y": xy[3]},
	}, nil
}

// dragRequest is swipe between two elements, holding first by default so lists start a reorder.
func dragRequest(args []string) (map[string]any, error) {
	hold, duration := longPress, 1000
	pos, err := flagSpec{values: map[string]func(string) error{
		"--hold":     durationFlag("--hold", 0, maxGesture, &hold),
		"--duration": durationFlag("--duration", time.Millisecond, maxGesture, &duration),
	}}.split(args)
	if err != nil {
		return nil, err
	}
	if len(pos) != 2 {
		return nil, &usageError{msg: "drag needs SRC and DST (each an @ref or " + selectorSyntax + ")"}
	}
	from, to := map[string]any{}, map[string]any{}
	if err := parseTarget(pos[0], from); err != nil {
		return nil, err
	}
	if err := parseTarget(pos[1], to); err != nil {
		return nil, err
	}
	return map[string]any{"cmd": "swipe", "from": from, "to": to, "hold_ms": hold, "duration_ms": duration}, nil
}

func pinchRequest(args []string) (map[string]any, error) {
	req := map[string]any{"cmd": "pinch"}
	switch len(args) {
	case 1:
	case 2:
		if err := parseTarget(args[0], req); err != nil {
			return nil, err
		}
		args = args[1:]
	default:
		return nil, &usageError{msg: "pinch needs [TARGET] in|out"}
	}
	if args[0] != "in" && args[0] != "out" {
		return nil, &usageError{msg: "pinch direction must be in or out"}
	}
	req["dir"] = args[0]
	return req, nil
}

func parseScreenshot(args []string) (runner, error) {
	refs := false
	pos, err := flagSpec{bools: map[string]*bool{"--refs": &refs}}.split(args)
	if err != nil {
		return nil, err
	}
	if len(pos) != 1 {
		return nil, &usageError{msg: "screenshot needs one FILE"}
	}
	file := pos[0]
	var format string
	switch strings.ToLower(filepath.Ext(file)) {
	case ".png":
		format = "png"
	case ".jpg", ".jpeg":
		format = "jpeg"
	default:
		return nil, &usageError{msg: "screenshot FILE must end in .png, .jpg or .jpeg"}
	}
	return func(ctx context.Context, d *device) error { return cmdScreenshot(ctx, d, file, refs, format) }, nil
}

// durationFlag parses a whole number of milliseconds from min to max into *ms.
func durationFlag(name string, min, max time.Duration, ms *int) func(string) error {
	return func(value string) error {
		d, err := time.ParseDuration(value)
		if err != nil || d < min || d > max || d%time.Millisecond != 0 {
			return &usageError{msg: fmt.Sprintf("%s needs a duration from %s to %s, like 500ms", name, min, max)}
		}
		*ms = int(d / time.Millisecond)
		return nil
	}
}

func waitRequest(args []string) (map[string]any, error) {
	gone := false
	timeout := int(defaultWaitTimeout / time.Millisecond)
	pos, err := flagSpec{
		bools:  map[string]*bool{"--gone": &gone},
		values: map[string]func(string) error{"--timeout": durationFlag("--timeout", time.Millisecond, maxWaitTimeout, &timeout)},
	}.split(args)
	if err != nil {
		return nil, err
	}
	if len(pos) != 1 {
		return nil, &usageError{msg: "wait needs one " + selectorSyntax + ", or --gone and an @ref"}
	}
	req := map[string]any{"cmd": "wait", "timeout_ms": timeout}
	if err := parseTarget(pos[0], req); err != nil {
		return nil, err
	}
	if _, ref := req["ref"]; ref && !gone {
		return nil, &usageError{msg: "wait @ref needs --gone: an element from the last output is on screen already"}
	}
	if gone {
		req["gone"] = true
	}
	return req, nil
}

const selectorSyntax = "a selector text=TEXT, text~=TEXT or id=NAME"

// parseTarget puts an @ref or a selector into the request fields that name a target.
func parseTarget(s string, req map[string]any) error {
	if ref, ok := strings.CutPrefix(s, "@"); ok {
		if ref == "" {
			return &usageError{msg: "expected @ref, got " + strconv.Quote(s)}
		}
		req["ref"] = ref
		return nil
	}
	sel, ok := parseSelector(s)
	if !ok {
		return &usageError{msg: "expected @ref or " + selectorSyntax + ", got " + strconv.Quote(s)}
	}
	req["sel"] = sel
	return nil
}

// parseSelector turns text=TEXT, text~=TEXT or id=NAME into the protocol object. Matching is the
// server's job.
func parseSelector(s string) (map[string]string, bool) {
	forms := []struct{ prefix, key string }{{"text~=", "text_contains"}, {"text=", "text"}, {"id=", "id"}}
	for _, f := range forms {
		if value, ok := strings.CutPrefix(s, f.prefix); ok {
			return map[string]string{f.key: value}, value != ""
		}
	}
	return nil, false
}

// sendReq turns a request builder's result into a runner.
func sendReq(req map[string]any, err error) (runner, error) {
	if err != nil {
		return nil, err
	}
	return send(req), nil
}

func send(req map[string]any) runner {
	return func(ctx context.Context, d *device) error { return request(ctx, d, req, false) }
}

// callVersioned sends a request other than hello and shutdown. It carries the embedded dex's
// sha256: a server of another version refuses it instead of ignoring fields it does not know.
func callVersioned(ctx context.Context, d *device, req map[string]any) (*response, error) {
	req["sha256"] = serverSHA
	return call(ctx, d, req)
}

// request sends one snapshot, action or wait request and prints the result.
func request(ctx context.Context, d *device, req map[string]any, full bool) error {
	want := expectFor(req)
	resp, err := callVersioned(ctx, d, req)
	var ce *cliError
	if errors.As(err, &ce) && ce.code == "timeout" && want.acts {
		ce.message += "; the action may or may not have run, run snapshot first"
	}
	if err != nil {
		return err
	}
	if err := checkResult(resp, want); err != nil {
		return err
	}
	if err := (&formatter{w: os.Stdout, full: full}).result(resp, want.snapshot); err != nil {
		return &cliError{code: "internal", message: "writing output: " + err.Error(), dispatched: want.acts}
	}
	return nil
}

func cmdKeyboard(ctx context.Context, d *device) error {
	resp, err := callVersioned(ctx, d, map[string]any{"cmd": "keyboard"})
	if err != nil {
		return err
	}
	if resp.Keyboard != "shown" && resp.Keyboard != "hidden" {
		return &cliError{code: "internal", message: "bad response from server: keyboard " + strconv.Quote(resp.Keyboard)}
	}
	_, err = fmt.Println("keyboard " + resp.Keyboard)
	return wrapWrite(err)
}

// cmdScreenshot saves the image to file. With refs the response is also a snapshot whose tree the
// server has delivered, so it is printed like one.
func cmdScreenshot(ctx context.Context, d *device, file string, refs bool, format string) error {
	req := map[string]any{"cmd": "screenshot", "format": format}
	if refs {
		req["refs"] = true
	}
	resp, err := callVersioned(ctx, d, req)
	if err != nil {
		return err
	}
	if refs {
		if err := checkResult(resp, expect{snapshot: true}); err != nil {
			return err
		}
	}
	img, err := base64.StdEncoding.DecodeString(resp.Image)
	if err != nil || len(img) == 0 || resp.Width <= 0 || resp.Height <= 0 {
		return &cliError{code: "internal", message: "bad response from server: no screenshot image"}
	}
	if err := os.WriteFile(file, img, 0o644); err != nil {
		return &cliError{code: "internal", message: "writing " + file + ": " + err.Error()}
	}
	f := &formatter{w: os.Stdout}
	f.line(fmt.Sprintf("screenshot %s (%dx%d %s)", file, resp.Width, resp.Height, format))
	if refs {
		return wrapWrite(f.result(resp, true))
	}
	return wrapWrite(f.err)
}

func wrapWrite(err error) error {
	if err != nil {
		return &cliError{code: "internal", message: "writing output: " + err.Error()}
	}
	return nil
}

// expect is what a successful response to a request must hold.
type expect struct {
	snapshot bool // windows and no view
	acts     bool // an action: a failure from here on may have run it
	matches  bool // wait (not --gone) and scroll --until: at least one match
}

func expectFor(req map[string]any) expect {
	cmd := req["cmd"].(string)
	_, until := req["until"]
	return expect{
		snapshot: cmd == "snapshot",
		acts:     isAction(cmd),
		matches:  (cmd == "wait" && req["gone"] != true) || (cmd == "scroll" && until),
	}
}

// flagSpec lists a command's flags: booleans, and flags with a value (--name value or
// --name=value).
type flagSpec struct {
	bools  map[string]*bool
	values map[string]func(value string) error
}

// split pulls the flags out of args, wherever they are, and returns the positional arguments.
func (s flagSpec) split(args []string) ([]string, error) {
	var pos []string
	for i := 0; i < len(args); i++ {
		a := args[i]
		if !strings.HasPrefix(a, "--") {
			pos = append(pos, a)
			continue
		}
		name, value, hasValue := strings.Cut(a, "=")
		if p, ok := s.bools[name]; ok && !hasValue {
			*p = true
			continue
		}
		set, ok := s.values[name]
		if !ok {
			return nil, &usageError{msg: "unknown flag " + a}
		}
		if !hasValue {
			if i+1 >= len(args) {
				return nil, &usageError{msg: name + " needs a value"}
			}
			i++
			value = args[i]
		}
		if err := set(value); err != nil {
			return nil, err
		}
	}
	return pos, nil
}
