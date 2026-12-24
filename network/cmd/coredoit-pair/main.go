// Command coredoit-pair stands in for the Mac app while a device is tried out. It keeps its key and one device in a
// folder of its own, which the person who tried it removes afterwards. It never touches registrations of the bridge.
//
//	coredoit-pair -state DIR -addr 192.168.0.5:28471 < number   pairs
//	coredoit-pair -state DIR run                                connects until its input ends, for coredoit-mcp -socket DIR/run/mcp.sock
package main

import (
	"bufio"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"time"

	"coredoit.local/android-use/network/engine"
	"coredoit.local/android-use/network/link"
	"coredoit.local/android-use/network/pair"
)

type device struct{ Key, Name, Addr string }

func main() {
	state := flag.String("state", "", "a folder for the key and the device")
	addr := flag.String("addr", "", "the address on the device's screen; when connecting, instead of the saved one")
	name := flag.String("name", "시험용 컴퓨터", "how the device lists this computer")
	flag.Parse()
	if err := work(*state, *addr, *name, flag.Arg(0)); err != nil {
		fmt.Fprintln(os.Stderr, "coredoit-pair:", err)
		os.Exit(1)
	}
}

func work(state, addr, name, what string) error {
	if state == "" {
		return errors.New("-state is needed")
	}
	if err := os.MkdirAll(state, 0o700); err != nil {
		return err
	}
	seed, err := seed(filepath.Join(state, "seed"))
	if err != nil {
		return err
	}
	saved := filepath.Join(state, "device.json")
	if what == "run" {
		var d device
		raw, err := os.ReadFile(saved)
		if err != nil || json.Unmarshal(raw, &d) != nil {
			return errors.New("no device is paired")
		}
		if addr != "" {
			d.Addr = addr
		}
		return run(seed, d, filepath.Join(state, "run", "mcp.sock"))
	}
	id, err := link.NewIdentity(seed)
	if err != nil {
		return err
	}
	line, err := bufio.NewReader(os.Stdin).ReadString('\n')
	if err != nil && err != io.EOF {
		return err
	}
	began := time.Now()
	dial := func(ctx context.Context) (net.Conn, error) { return (&net.Dialer{}).DialContext(ctx, "tcp", addr) }
	pin := strings.Join(strings.Fields(line), "")
	peer, err := pair.Join(context.Background(), dial, id, pin, pair.Self{App: "try", Name: name})
	if err != nil {
		return err
	}
	raw, _ := json.Marshal(device{peer.Key.String(), peer.Name, addr})
	if err := os.WriteFile(saved, raw, 0o600); err != nil {
		return err
	}
	fmt.Printf("paired once=%v in %v\n", peer.Once, time.Since(began).Round(time.Millisecond))
	return nil
}

func seed(path string) ([]byte, error) {
	if raw, err := os.ReadFile(path); err == nil {
		return raw, nil
	}
	raw, err := link.NewSeed()
	if err != nil {
		return nil, err
	}
	return raw, os.WriteFile(path, raw, 0o600)
}

func run(seed []byte, d device, socket string) error {
	in, orders := io.Pipe()
	go func() {
		send := json.NewEncoder(orders)
		send.Encode(map[string]any{"op": "start", "seed": base64.RawURLEncoding.EncodeToString(seed), "socket": socket, "app": "try"})
		send.Encode(map[string]any{"op": "device", "key": d.Key, "routes": []map[string]string{{"name": "wifi", "addr": d.Addr}}})
		send.Encode(map[string]any{"op": "check"})
		io.Copy(orders, os.Stdin)
		orders.Close()
	}()
	return engine.Run(in, os.Stdout)
}
