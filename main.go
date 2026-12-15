// Command adbx drives a real Android device for AI agents: text snapshots with refs, taps,
// scrolls, text input and keys, through a dex server run by app_process. See README.md.
package main

import (
	"context"
	"errors"
	"fmt"
	"math"
	"os"
	"strconv"
	"strings"
	"time"
)

const commandTimeout = 30 * time.Second

const usageText = `usage: adbx [-s SERIAL] <command> [args]

commands:
  open [--idle 10m]          push and start the server (reuse it if already running)
  snapshot [--full]          print the screen as text; elements get @refs
  tap [--long] @ref | X Y    tap an element or a point, then print what changed
  scroll [@ref] up|down      swipe inside an element (or the screen), then print what changed
  fill @ref TEXT             replace the text of an input ("" clears it)
  key back|enter|home        press a key, then print what changed
  close                      stop the server and release UiAutomation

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
	if cmd == "-h" || cmd == "--help" || cmd == "help" {
		fmt.Println(usageText)
		return cmd, nil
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
		pos, err := valueFlags(args, "--idle", func(value string) error {
			d, err := time.ParseDuration(value)
			if err != nil || d < 0 || d%time.Second != 0 {
				return &usageError{msg: "--idle needs a whole number of seconds like 10m, 90s or 0"}
			}
			if d/time.Second > math.MaxInt32 {
				return &usageError{msg: fmt.Sprintf("--idle is at most %ds", math.MaxInt32)}
			}
			idle = int(d / time.Second)
			return nil
		})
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
		pos, err := boolFlags(args, map[string]*bool{"--full": &full})
		if err != nil {
			return nil, err
		}
		if len(pos) != 0 {
			return nil, &usageError{msg: "snapshot takes no arguments"}
		}
		return func(ctx context.Context, d *device) error {
			return request(ctx, d, map[string]any{"cmd": "snapshot"}, full, true)
		}, nil
	case "tap":
		return parseTap(args)
	case "scroll":
		return parseScroll(args)
	case "fill":
		if len(args) != 2 {
			return nil, &usageError{msg: `fill needs @ref and TEXT (use "" to clear)`}
		}
		ref, err := parseRef(args[0])
		if err != nil {
			return nil, err
		}
		return action(map[string]any{"cmd": "fill", "ref": ref, "text": args[1]}), nil
	case "key":
		if len(args) != 1 || (args[0] != "back" && args[0] != "enter" && args[0] != "home") {
			return nil, &usageError{msg: "key needs back, enter or home"}
		}
		return action(map[string]any{"cmd": "key", "key": args[0]}), nil
	default:
		return nil, &usageError{msg: "unknown command " + strconv.Quote(cmd)}
	}
}

func parseTap(args []string) (runner, error) {
	long := false
	pos, err := boolFlags(args, map[string]*bool{"--long": &long})
	if err != nil {
		return nil, err
	}
	req := map[string]any{"cmd": "tap"}
	if long {
		req["long"] = true
	}
	switch len(pos) {
	case 1:
		ref, err := parseRef(pos[0])
		if err != nil {
			return nil, err
		}
		req["ref"] = ref
	case 2:
		x, errX := strconv.Atoi(pos[0])
		y, errY := strconv.Atoi(pos[1])
		if errX != nil || errY != nil || x < 0 || y < 0 {
			return nil, &usageError{msg: "tap needs @ref or two non-negative integers X Y"}
		}
		req["x"], req["y"] = x, y
	default:
		return nil, &usageError{msg: "tap needs @ref or X Y"}
	}
	return action(req), nil
}

func parseScroll(args []string) (runner, error) {
	req := map[string]any{"cmd": "scroll"}
	switch len(args) {
	case 1:
	case 2:
		ref, err := parseRef(args[0])
		if err != nil {
			return nil, err
		}
		req["ref"] = ref
		args = args[1:]
	default:
		return nil, &usageError{msg: "scroll needs [@ref] up|down"}
	}
	if args[0] != "up" && args[0] != "down" {
		return nil, &usageError{msg: "scroll direction must be up or down"}
	}
	req["dir"] = args[0]
	return action(req), nil
}

func parseRef(s string) (string, error) {
	ref, ok := strings.CutPrefix(s, "@")
	if !ok || ref == "" {
		return "", &usageError{msg: "expected @ref, got " + strconv.Quote(s)}
	}
	return ref, nil
}

func action(req map[string]any) runner {
	return func(ctx context.Context, d *device) error { return request(ctx, d, req, false, false) }
}

func request(ctx context.Context, d *device, req map[string]any, full, isSnapshot bool) error {
	resp, err := call(ctx, d, req)
	if err != nil {
		return err
	}
	if err := checkResult(resp, isSnapshot); err != nil {
		return err
	}
	if err := (&formatter{w: os.Stdout, full: full}).result(resp, isSnapshot); err != nil {
		return &cliError{code: "internal", message: "writing output: " + err.Error(), dispatched: !isSnapshot}
	}
	return nil
}

// boolFlags pulls the given boolean flags out of args, wherever they are.
func boolFlags(args []string, known map[string]*bool) ([]string, error) {
	var pos []string
	for _, a := range args {
		if p, ok := known[a]; ok {
			*p = true
			continue
		}
		if strings.HasPrefix(a, "--") {
			return nil, &usageError{msg: "unknown flag " + a}
		}
		pos = append(pos, a)
	}
	return pos, nil
}

// valueFlags pulls one valued flag (--name value or --name=value) out of args.
func valueFlags(args []string, flag string, set func(value string) error) ([]string, error) {
	var pos []string
	for i := 0; i < len(args); i++ {
		a := args[i]
		name, value, hasValue := strings.Cut(a, "=")
		if name != flag {
			if strings.HasPrefix(a, "--") {
				return nil, &usageError{msg: "unknown flag " + a}
			}
			pos = append(pos, a)
			continue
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
