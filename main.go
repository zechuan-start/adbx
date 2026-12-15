// Command adbx drives a real Android device for AI agents: text snapshots with refs, taps,
// scrolls, text input and keys, through a dex server run by app_process. See README.md.
package main

import (
	"context"
	"errors"
	"fmt"
	"math"
	"os"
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

const usageText = `usage: adbx [-s SERIAL] <command> [args]

commands:
  open [--idle 10m]              push and start the server (reuse it if already running)
  snapshot [--full]              print the screen as text; elements get @refs
  tap [--long] TARGET | X Y      tap an element or a point, then print what changed
  scroll [TARGET] DIR [--until SEL]
                                 swipe inside an element (or the screen) toward DIR: up, down,
                                 left or right; --until repeats until SEL is on screen
  fill TARGET TEXT               replace the text of an input ("" clears it)
  wait [--gone] [--timeout 10s] SEL
                                 wait until SEL is on screen (--gone: until it is not), then
                                 print what changed
  key back|enter|home            press a key, then print what changed
  close                          stop the server and release UiAutomation
  doctor                         check adb, the device and UiAutomation, one line each
  version                        print the adbx version and the embedded dex sha256

TARGET: @ref from the last output, or SEL
SEL: text=TEXT (text or description equals TEXT), text~=TEXT (contains TEXT),
     id=NAME (resource id, as shown after #)

device: -s SERIAL, else $ANDROID_SERIAL, else the only connected device`

type cliError struct {
	code       string
	message    string
	dispatched bool
}

func (e *cliError) Error() string { return e.code + ": " + e.message }

func timeoutError() *cliError {
	return &cliError{code: "timeout", message: fmt.Sprintf("no response within %s", commandTimeout)}
}

// usageError means the command line itself is wrong: exit code 2.
type usageError struct{ msg string }

func (e *usageError) Error() string { return e.msg }

func main() {
	os.Exit(run(os.Args[1:]))
}

func run(args []string) int {
	cmd, err := dispatch(args)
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
	if ce.code == "timeout" && isAction(cmd) {
		msg += "; the action may or may not have run, run snapshot first"
	}
	if ce.dispatched {
		msg += " (the action may have run; run snapshot before retrying)"
	}
	fmt.Fprintln(os.Stderr, msg)
	return 1
}

func isAction(cmd string) bool {
	return cmd == "tap" || cmd == "scroll" || cmd == "fill" || cmd == "key"
}

// dispatch runs one command and returns its name for error reporting.
func dispatch(args []string) (string, error) {
	var serial string
	if len(args) >= 1 && args[0] == "-s" {
		if len(args) < 2 {
			return "", &usageError{msg: "-s needs a serial"}
		}
		if args[1] == "" {
			return "", &usageError{msg: "-s needs a non-empty serial"}
		}
		serial, args = args[1], args[2:]
	}
	if len(args) == 0 {
		return "", &usageError{msg: "missing command"}
	}
	cmd, rest := args[0], args[1:]
	switch cmd {
	case "-h", "--help", "help":
		fmt.Println(usageText)
		return cmd, nil
	case "version", "--version":
		if len(rest) != 0 {
			return cmd, &usageError{msg: "version takes no arguments"}
		}
		fmt.Printf("adbx %s (%s/%s, %s)\ndex sha256 %s\n", version, runtime.GOOS, runtime.GOARCH, runtime.Version(), serverSHA)
		return cmd, nil
	case "doctor":
		// Doctor reports a missing adb server or device as a check line, so it resolves the
		// device itself.
		if len(rest) != 0 {
			return cmd, &usageError{msg: "doctor takes no arguments"}
		}
		ctx, cancel := context.WithTimeout(context.Background(), commandTimeout)
		defer cancel()
		return cmd, cmdDoctor(ctx, serial)
	}
	run, err := parse(cmd, rest)
	if err != nil {
		return cmd, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), commandTimeout)
	defer cancel()
	d, err := resolveDevice(ctx, serial)
	if err != nil {
		return cmd, err
	}
	return cmd, run(ctx, d)
}

type runner func(ctx context.Context, d *device) error

// parse validates the arguments before anything touches adb.
func parse(cmd string, args []string) (runner, error) {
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
		full := false
		pos, err := flagSpec{bools: map[string]*bool{"--full": &full}}.split(args)
		if err != nil {
			return nil, err
		}
		if len(pos) != 0 {
			return nil, &usageError{msg: "snapshot takes no arguments"}
		}
		return func(ctx context.Context, d *device) error {
			return request(ctx, d, map[string]any{"cmd": "snapshot"}, full)
		}, nil
	case "tap":
		return parseTap(args)
	case "scroll":
		return parseScroll(args)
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
		req, err := waitRequest(args)
		if err != nil {
			return nil, err
		}
		return send(req), nil
	case "key":
		if len(args) != 1 || (args[0] != "back" && args[0] != "enter" && args[0] != "home") {
			return nil, &usageError{msg: "key needs back, enter or home"}
		}
		return send(map[string]any{"cmd": "key", "key": args[0]}), nil
	default:
		return nil, &usageError{msg: "unknown command " + strconv.Quote(cmd)}
	}
}

func parseTap(args []string) (runner, error) {
	long := false
	pos, err := flagSpec{bools: map[string]*bool{"--long": &long}}.split(args)
	if err != nil {
		return nil, err
	}
	req := map[string]any{"cmd": "tap"}
	if long {
		req["long"] = true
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
	return send(req), nil
}

func parseScroll(args []string) (runner, error) {
	req := map[string]any{"cmd": "scroll"}
	pos, err := flagSpec{values: map[string]func(string) error{"--until": func(value string) error {
		sel, ok := parseSelector(value)
		if !ok {
			return &usageError{msg: "--until needs " + selectorSyntax + ", got " + strconv.Quote(value)}
		}
		req["until"] = sel
		return nil
	}}}.split(args)
	if err != nil {
		return nil, err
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
	return send(req), nil
}

func waitRequest(args []string) (map[string]any, error) {
	gone := false
	timeout := defaultWaitTimeout
	pos, err := flagSpec{
		bools: map[string]*bool{"--gone": &gone},
		values: map[string]func(string) error{"--timeout": func(value string) error {
			d, err := time.ParseDuration(value)
			if err != nil || d < time.Millisecond || d > maxWaitTimeout || d%time.Millisecond != 0 {
				return &usageError{msg: fmt.Sprintf("--timeout needs a duration from 1ms to %s, like 5s", maxWaitTimeout)}
			}
			timeout = d
			return nil
		}},
	}.split(args)
	if err != nil {
		return nil, err
	}
	if len(pos) != 1 {
		return nil, &usageError{msg: "wait needs one " + selectorSyntax}
	}
	sel, ok := parseSelector(pos[0])
	if !ok {
		return nil, &usageError{msg: "wait needs " + selectorSyntax + ", got " + strconv.Quote(pos[0])}
	}
	req := map[string]any{"cmd": "wait", "sel": sel, "timeout_ms": int(timeout / time.Millisecond)}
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

func send(req map[string]any) runner {
	return func(ctx context.Context, d *device) error { return request(ctx, d, req, false) }
}

// request sends one snapshot, action or wait request and prints the result. The request carries
// the embedded dex's sha256: a server of another version refuses it instead of ignoring fields it
// does not know.
func request(ctx context.Context, d *device, req map[string]any, full bool) error {
	want := expectFor(req)
	req["sha256"] = serverSHA
	resp, err := call(ctx, d, req)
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
