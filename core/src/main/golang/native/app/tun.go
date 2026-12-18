package app

import (
	"net"
	"sync"
	"syscall"

	"cfa/native/platform"
)

var tunContextMu sync.RWMutex
var markSocketImpl func(fd int) bool
var querySocketUidImpl func(protocol int, source, target string) int

func MarkSocket(fd int) bool {
	tunContextMu.RLock()
	fn := markSocketImpl
	tunContextMu.RUnlock()
	return fn(fd)
}

func QuerySocketUid(source, target net.Addr) int {
	var protocol int

	switch source.Network() {
	case "udp", "udp4", "udp6":
		protocol = syscall.IPPROTO_UDP
	case "tcp", "tcp4", "tcp6":
		protocol = syscall.IPPROTO_TCP
	default:
		return -1
	}

	if PlatformVersion() < 29 {
		return platform.QuerySocketUidFromProcFs(source, target)
	}

	tunContextMu.RLock()
	fn := querySocketUidImpl
	tunContextMu.RUnlock()
	return fn(protocol, source.String(), target.String())
}

func ApplyTunContext(markSocket func(fd int) bool, querySocketUid func(int, string, string) int) {
	if markSocket == nil {
		// When TUN is not running, outbound sockets do not need VpnService.protect
		markSocket = func(fd int) bool { return true }
	}

	if querySocketUid == nil {
		querySocketUid = func(int, string, string) int { return -1 }
	}

	tunContextMu.Lock()
	markSocketImpl = markSocket
	querySocketUidImpl = querySocketUid
	tunContextMu.Unlock()
}

func init() {
	ApplyTunContext(nil, nil)
}
