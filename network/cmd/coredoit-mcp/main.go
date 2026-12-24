// Command coredoit-mcp is what an AI program starts. It speaks MCP on standard input and output and hands every tool
// call to the Coredoit app of the same person, which it starts when needed. It opens no network connection and holds no
// key.
package main

import (
	"flag"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"

	"coredoit.local/android-use/network/local"
)

func main() {
	path := flag.String("socket", "", "where the Coredoit app listens")
	flag.Parse()
	if *path == "" {
		var err error
		if *path, err = local.Socket(); err != nil {
			fmt.Fprintln(os.Stderr, "coredoit-mcp: no home folder")
			os.Exit(1)
		}
	}
	s := newServer(*path, os.Stdout)
	if app := bundle(); app != "" {
		s.wake = func() bool { return exec.Command("/usr/bin/open", "-g", app, "--args", "--background").Run() == nil }
	}
	s.run(os.Stdin)
}

// bundle is the app this program is a part of: Name.app/Contents/Helpers/coredoit-mcp. Elsewhere, in a test, it is "".
func bundle() string {
	own, err := os.Executable()
	if err == nil {
		own, err = filepath.EvalSymlinks(own)
	}
	contents := filepath.Dir(filepath.Dir(own))
	app := filepath.Dir(contents)
	if err != nil || filepath.Base(contents) != "Contents" || filepath.Ext(app) != ".app" {
		return ""
	}
	return app
}
