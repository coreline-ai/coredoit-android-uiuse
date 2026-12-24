// Command coredoit-engine is started by the Mac app and works only for it: orders arrive on standard input, news leave
// on standard output, and it ends with the app.
package main

import (
	"os"

	"coredoit.local/android-use/network/engine"
)

func main() {
	if engine.Run(os.Stdin, os.Stdout) != nil {
		os.Exit(1)
	}
}
