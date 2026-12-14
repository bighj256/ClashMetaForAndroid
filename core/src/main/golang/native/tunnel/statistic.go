package tunnel

import (
	"cfa/native/app"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

type ConnectionItem struct {
	ID          string   `json:"id"`
	Uid         int      `json:"uid"`
	Process     string   `json:"process"`
	SrcIP       string   `json:"srcIp"`
	InboundType string   `json:"inboundType"`
	Host        string   `json:"host"`
	DstPort     int      `json:"dstPort"`
	Network     string   `json:"network"`
	Rule        string   `json:"rule"`
	RulePayload string   `json:"rulePayload"`
	Chains      []string `json:"chains"`
	Upload      int64    `json:"upload"`
	Download    int64    `json:"download"`
	StartTime   int64    `json:"startTime"`
	Active      bool     `json:"active"`
}

func ResetStatistic() {
	statistic.DefaultManager.ResetStatistic()
}

func Now() (up int64, down int64) {
	return statistic.DefaultManager.Now()
}

func Total() (up int64, down int64) {
	return statistic.DefaultManager.Total()
}

func Connections() []*ConnectionItem {
	snap := statistic.DefaultManager.Snapshot()
	if snap == nil || len(snap.Connections) == 0 {
		return []*ConnectionItem{}
	}

	result := make([]*ConnectionItem, 0, len(snap.Connections))
	for _, info := range snap.Connections {
		if info == nil || info.Metadata == nil {
			continue
		}

		m := info.Metadata
		uid := int(m.Uid)
		proc := m.Process
		if proc == "" && uid > 0 {
			proc = app.QueryAppByUid(uid)
		}

		host := m.Host
		if host == "" {
			host = m.SniffHost
		}
		if host == "" && m.DstIP.IsValid() {
			host = m.DstIP.String()
		}

		srcIp := ""
		if m.SrcIP.IsValid() {
			srcIp = m.SrcIP.Unmap().String()
		}
		inboundType := m.Type.String()

		chains := make([]string, len(info.Chain))
		copy(chains, info.Chain)

		result = append(result, &ConnectionItem{
			ID:          info.UUID.String(),
			Uid:         uid,
			Process:     proc,
			SrcIP:       srcIp,
			InboundType: inboundType,
			Host:        host,
			DstPort:     int(m.DstPort),
			Network:     m.NetWork.String(),
			Rule:        info.Rule,
			RulePayload: info.RulePayload,
			Chains:      chains,
			Upload:      info.UploadTotal.Load(),
			Download:    info.DownloadTotal.Load(),
			StartTime:   info.Start.UnixMilli(),
			Active:      true,
		})
	}
	return result
}
