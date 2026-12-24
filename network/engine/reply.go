package engine

import "encoding/json"

// reply is the result of a tool call as the AI gets it. One from the device is handed on unchanged.
type reply struct {
	raw   json.RawMessage
	error bool
	kinds []string // of its parts
	text  string   // the first part, if that is text
}

type part struct {
	Type string `json:"type"`
	Text string `json:"text"`
}

func received(raw json.RawMessage) (reply, error) {
	var body struct {
		IsError bool   `json:"isError"`
		Content []part `json:"content"`
	}
	if err := json.Unmarshal(raw, &body); err != nil {
		return reply{}, err
	}
	r := reply{raw: raw, error: body.IsError}
	for i, p := range body.Content {
		r.kinds = append(r.kinds, p.Type)
		if i == 0 && p.Type == "text" {
			r.text = p.Text
		}
	}
	return r, nil
}

// fields reads the JSON object that the device puts first in its answers.
func (r reply) fields() map[string]any {
	var fields map[string]any
	if json.Unmarshal([]byte(r.text), &fields) != nil {
		return nil
	}
	return fields
}

func (r reply) field(name string) string {
	text, _ := r.fields()[name].(string)
	return text
}

func (r reply) flag(name string) bool {
	yes, _ := r.fields()[name].(bool)
	return yes
}

func made(failed bool, texts ...string) reply {
	body := map[string]any{}
	parts := []part{}
	kinds := []string{}
	for _, t := range texts {
		parts, kinds = append(parts, part{"text", t}), append(kinds, "text")
	}
	body["content"] = parts
	if failed {
		body["isError"] = true
	}
	raw, _ := json.Marshal(body)
	return reply{raw: raw, error: failed, kinds: kinds, text: texts[0]}
}

func failure(text string) reply { return made(true, text) }

func data(fields map[string]any, failed bool, notes ...string) reply {
	raw, _ := json.Marshal(fields)
	return made(failed, append([]string{string(raw)}, notes...)...)
}

// refused is a request that never left this computer.
func refused(code, note string) reply {
	return data(map[string]any{"outcome": "not_sent", "errorCode": code}, true, note)
}
