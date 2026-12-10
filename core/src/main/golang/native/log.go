package main

//#include "bridge.h"
import "C"

import (
	"strings"
	"sync"
	"time"
	"unsafe"

	"github.com/metacubex/mihomo/log"
)

type message struct {
	Level   string `json:"level"`
	Message string `json:"message"`
	Time    int64  `json:"time"`
}

const maxLogRingSize = 2000
const maxLogQueryCount = 500
const maxLogQueryBytes = 200 * 1024

var (
	logRingMu sync.Mutex
	logRing   = make([]*message, 0, 256)
)

func appendLogRing(level string, payload string, ts int64) {
	logRingMu.Lock()
	if len(logRing) >= maxLogRingSize {
		copy(logRing, logRing[1:])
		logRing[len(logRing)-1] = &message{
			Level:   level,
			Message: payload,
			Time:    ts,
		}
	} else {
		logRing = append(logRing, &message{
			Level:   level,
			Message: payload,
			Time:    ts,
		})
	}
	logRingMu.Unlock()
}

//export queryLogs
func queryLogs() *C.char {
	logRingMu.Lock()
	n := len(logRing)
	limit := n
	if limit > maxLogQueryCount {
		limit = maxLogQueryCount
	}
	out := make([]*message, 0, limit)
	estBytes := 2
	for i := 0; i < limit; i++ {
		m := logRing[n-1-i]
		entrySize := len(m.Message) + len(m.Level) + 64
		if len(out) > 0 && estBytes+entrySize > maxLogQueryBytes {
			break
		}
		out = append(out, m)
		estBytes += entrySize
	}
	logRingMu.Unlock()
	return marshalJson(out)
}

//export clearLogs
func clearLogs() {
	logRingMu.Lock()
	logRing = logRing[:0]
	logRingMu.Unlock()
}

func init() {
	go func() {
		sub := log.Subscribe()
		defer log.UnSubscribe(sub)

		for msg := range sub {
			if msg.LogLevel >= log.Level() || strings.HasPrefix(msg.Payload, "[APP]") {
				appendLogRing(msg.LogLevel.String(), msg.Payload, time.Now().UnixMilli())
			}

			cPayload := C.CString(msg.Payload)

			switch msg.LogLevel {
			case log.INFO:
				C.log_info(cPayload)
			case log.ERROR:
				C.log_error(cPayload)
			case log.WARNING:
				C.log_warn(cPayload)
			case log.DEBUG:
				C.log_debug(cPayload)
			case log.SILENT:
				C.log_verbose(cPayload)
			}
		}
	}()
}

//export subscribeLogcat
func subscribeLogcat(remote unsafe.Pointer) {
	go func(remote unsafe.Pointer) {
		sub := log.Subscribe()
		defer log.UnSubscribe(sub)

		for msg := range sub {
			if msg.LogLevel < log.Level() && !strings.HasPrefix(msg.Payload, "[APP]") {
				continue
			}

			rMsg := &message{
				Level:   msg.LogLevel.String(),
				Message: msg.Payload,
				Time:    time.Now().UnixNano() / 1000 / 1000,
			}

			if C.logcat_received(remote, marshalJson(rMsg)) != 0 {
				C.release_object(remote)

				log.Debugln("Logcat subscriber closed")

				break
			}
		}
	}(remote)

	log.Infoln("[APP] Logcat level: %s", log.Level().String())
}
