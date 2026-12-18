package tun

import (
	"encoding/json"
	"io"
	"net"
	"net/netip"
	"strings"
	"sync/atomic"
	"time"

	"github.com/metacubex/mihomo/component/proxydialer"
	C "github.com/metacubex/mihomo/constant"
	P "github.com/metacubex/mihomo/constant/provider"
	LC "github.com/metacubex/mihomo/listener/config"
	"github.com/metacubex/mihomo/listener/sing_tun"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"
)

type fullTunnel interface {
	C.Tunnel
	P.Tunnel
	proxydialer.Tunnel
}

type tunLoopbackGuard struct {
	fullTunnel
	prefixes4 []netip.Prefix
	prefixes6 []netip.Prefix
	lastWarn  atomic.Int64
}

var (
	_ C.Tunnel           = (*tunLoopbackGuard)(nil)
	_ P.Tunnel           = (*tunLoopbackGuard)(nil)
	_ proxydialer.Tunnel = (*tunLoopbackGuard)(nil)
)

func (g *tunLoopbackGuard) isTunSelfDst(metadata *C.Metadata) bool {
	if metadata == nil || !metadata.DstIP.IsValid() {
		return false
	}
	ip := metadata.DstIP.Unmap()
	if ip.Is4() {
		for _, p := range g.prefixes4 {
			if p.Contains(ip) {
				return true
			}
		}
	} else {
		for _, p := range g.prefixes6 {
			if p.Contains(ip) {
				return true
			}
		}
	}
	return false
}

func (g *tunLoopbackGuard) warnDrop(proto string, metadata *C.Metadata) {
	now := time.Now().Unix()
	prev := g.lastWarn.Load()
	if now-prev >= 30 && g.lastWarn.CompareAndSwap(prev, now) {
		log.Warnln("[LOOPBACK-GUARD] Dropped self-looping %s packet targeting TUN subnet: %s -> %s",
			proto, metadata.SourceAddress(), metadata.RemoteAddress())
	}
}

func (g *tunLoopbackGuard) HandleTCPConn(conn net.Conn, metadata *C.Metadata) {
	if g.isTunSelfDst(metadata) {
		g.warnDrop("TCP", metadata)
		_ = conn.Close()
		return
	}
	g.fullTunnel.HandleTCPConn(conn, metadata)
}

func (g *tunLoopbackGuard) HandleUDPPacket(packet C.UDPPacket, metadata *C.Metadata) {
	if g.isTunSelfDst(metadata) {
		g.warnDrop("UDP", metadata)
		packet.Drop()
		return
	}
	g.fullTunnel.HandleUDPPacket(packet, metadata)
}

func Start(fd int, stack, gateway, portal, dns string) (io.Closer, error) {
	log.Debugln("TUN: fd = %d, stack = %s, gateway = %s, portal = %s, dns = %s", fd, stack, gateway, portal, dns)

	tunStack, ok := C.StackTypeMapping[strings.ToLower(stack)]
	if !ok {
		tunStack = C.TunSystem
	}

	var prefix4 []netip.Prefix
	var prefix6 []netip.Prefix
	for _, gatewayStr := range strings.Split(gateway, ",") { // "172.19.0.1/30" or "172.19.0.1/30,fdfe:dcba:9876::1/126"
		gatewayStr = strings.TrimSpace(gatewayStr)
		if len(gatewayStr) == 0 {
			continue
		}
		prefix, err := netip.ParsePrefix(gatewayStr)
		if err != nil {
			log.Errorln("TUN:", err)
			return nil, err
		}

		if prefix.Addr().Is4() {
			prefix4 = append(prefix4, prefix)
		} else {
			prefix6 = append(prefix6, prefix)
		}
	}

	var dnsHijack []string
	for _, dnsStr := range strings.Split(dns, ",") { // "172.19.0.2" or "0.0.0.0"
		dnsStr = strings.TrimSpace(dnsStr)
		if len(dnsStr) == 0 {
			continue
		}
		dnsHijack = append(dnsHijack, net.JoinHostPort(dnsStr, "53"))
	}

	options := LC.Tun{
		Enable:              true,
		Device:              sing_tun.InterfaceName,
		Stack:               tunStack,
		DNSHijack:           dnsHijack,
		AutoRoute:           false, // had set route in TunService.kt
		AutoDetectInterface: false, // implements by VpnService::protect
		Inet4Address:        prefix4,
		Inet6Address:        prefix6,
		MTU:                 9000, // private const val TUN_MTU = 9000 in TunService.kt
		FileDescriptor:      fd,
	}

	tunOptions, _ := json.Marshal(options)
	log.Debugln(string(tunOptions))

	guardedTunnel := &tunLoopbackGuard{
		fullTunnel: tunnel.Tunnel,
		prefixes4:  prefix4,
		prefixes6:  prefix6,
	}

	listener, err := sing_tun.New(options, guardedTunnel)
	if err != nil {
		log.Errorln("TUN:", err)
		return nil, err
	}

	return listener, nil
}
