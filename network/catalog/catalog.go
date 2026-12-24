// Package catalog holds the tools an AI program sees. They are shown without a device, because AI programs read the
// list once and keep it. What a session really allows is settled with the device when it connects.
package catalog

import (
	_ "embed"
	"encoding/json"
	"reflect"
)

// Revision goes up when a required tool changes its schema. It only tells which app is older.
const Revision = 1

// Versions of MCP this program speaks with both sides, newest first.
var Versions = []string{"2025-11-25", "2025-06-18", "2025-03-26"}

// How a tool is used.
const (
	Manage   = "manage"   // answered on this computer
	Required = "required" // every device app has it, with exactly this schema
	Optional = "optional" // depends on the session
	Hidden   = "hidden"   // like optional, but used only under another name
)

const (
	Connect    = "android_connect"
	State      = "android_connection_status"
	Disconnect = "android_disconnect"
	Status     = "android_status"
	Screen     = "android_screen"
	Observe    = "android_observe"
	OpenApp    = "android_open_app"
	SwitchApp  = "android_switch_app"
	Frame      = "android_frame"
	Screenshot = "android_screenshot"
	End        = "android_end_batch"
)

type Tool struct {
	Name        string          `json:"name"`
	Description string          `json:"description"`
	InputSchema json.RawMessage `json:"inputSchema"`
	Annotations json.RawMessage `json:"annotations,omitempty"`
	Use         string          `json:"use,omitempty"`
}

//go:embed tools.json
var source []byte

// All is every tool, in the order it is shown.
var All = func() (tools []Tool) {
	if err := json.Unmarshal(source, &tools); err != nil {
		panic(err)
	}
	return tools
}()

// Shown is the answer to tools/list.
func Shown() []Tool {
	var shown []Tool
	for _, t := range All {
		if t.Use != Hidden {
			t.Use = ""
			shown = append(shown, t)
		}
	}
	return shown
}

func Find(name string) (Tool, bool) {
	for _, t := range All {
		if t.Name == name {
			return t, true
		}
	}
	return Tool{}, false
}

// Looks reports whether a tool only looks. Asking twice does no harm, unlike anything that may act on the device.
// An unknown tool may act.
func Looks(name string) bool {
	switch name {
	case Status, "android_list_apps", "android_find", Screen, "android_wait", Observe, "android_text_read":
		return true
	}
	return false
}

// SameSchema compares meaning, not spelling.
func SameSchema(a, b json.RawMessage) bool {
	var x, y any
	return json.Unmarshal(a, &x) == nil && json.Unmarshal(b, &y) == nil && reflect.DeepEqual(x, y)
}
