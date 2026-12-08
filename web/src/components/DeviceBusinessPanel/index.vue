<template>
  <div class="biz-panel">
    <div class="biz-toolbar">
      <span class="biz-meta">最近采集：{{ formatTime(summary.lastCollectTime) }}</span>
      <!-- 这个按钮是唯一会主动叫醒设备的入口：其余区块（WAN / WLAN / SIP / LAN）
           点开都是读本地快照，不下发任何 RPC -->
      <el-button
        type="primary"
        size="mini"
        icon="el-icon-refresh"
        title="向设备发起一轮读取（会唤醒设备）"
        :loading="collecting"
        @click="collect"
      >重新采集</el-button>
    </div>

    <el-alert
      v-if="message"
      :title="message"
      :type="messageType"
      show-icon
      :closable="false"
      class="biz-alert"
    />

    <!-- ============ 设备信息卡（ITMS 悬浮详情样式） ============ -->
    <div class="dev-card">
      <div class="dev-card-title">{{ devTitle }} 详情</div>
      <div class="dev-card-body">
        <div v-for="row in deviceRows" :key="row.label" class="dev-row">
          <span class="k">{{ row.label }}:</span>
          <span class="v" :class="{ 'v-strong': row.strong }">{{ row.value }}</span>
        </div>
      </div>
    </div>

    <!-- ============ WAN 连接卡片 ============ -->
    <div class="section-title">WAN 连接（{{ wanItems.length }}）</div>
    <template v-if="wanItems.length">
      <el-card v-for="item in wanItems" :key="item.path" shadow="never" class="wan-card">
        <div slot="header" class="wan-head">
          <div class="wan-head-left">
            <span class="wan-name">WAN - {{ item.title }}</span>
            <span :class="item.up ? 'status-ok' : 'status-bad'">
              <i :class="item.up ? 'el-icon-success' : 'el-icon-error'" />
              {{ item.uptimeText }}
            </span>
          </div>
          <div v-if="isTr069Wan(item)" class="wan-head-actions">
            <el-tag size="mini" type="warning">TR069 保护</el-tag>
          </div>
          <div v-else-if="canDeviceManage" class="wan-head-actions">
            <el-button
              type="text"
              size="mini"
              icon="el-icon-edit"
              :disabled="wanOperatingPath === item.path"
              @click="openWanEdit(item)"
            >修改</el-button>
            <el-button
              type="text"
              size="mini"
              icon="el-icon-delete"
              class="wan-del-btn"
              :loading="wanOperatingPath === item.path"
              @click="confirmDeleteWan(item)"
            >删除</el-button>
          </div>
        </div>
        <div class="wan-body">
          <div class="wan-row">
            <span class="k">连接模式/地址类型:</span>
            <span class="v">
              {{ item.connMode }}
              <el-tag v-if="item.ipProtocol" size="mini" :type="ipTagType(item.ipProtocol)">
                {{ item.ipProtocol }}
              </el-tag>
              <el-tag v-if="item.addrType" size="mini" type="info">{{ item.addrType }}</el-tag>
              <el-tag v-if="item.natEnabled" size="mini">NAT</el-tag>
              <el-tag v-if="item.mtu" size="mini">MTU/{{ item.mtu }}</el-tag>
            </span>
          </div>
          <div class="wan-row">
            <span class="k">业务模式:</span>
            <span class="v v-strong">{{ item.service }}</span>
          </div>
          <div class="wan-row">
            <span class="k">端口绑定:</span>
            <span class="v">{{ item.bindPorts || '未绑定' }}</span>
          </div>
          <div class="wan-row">
            <span class="k">MAC地址:</span>
            <span class="v">{{ show(item.params.MACAddress) }}</span>
          </div>
          <div class="wan-row">
            <span class="k">VLAN ID:</span>
            <span class="v v-strong">{{ show(item.vlanId) }}</span>
          </div>
          <div class="wan-row">
            <span class="k">IP地址/子网掩码:</span>
            <span class="v">
              <span class="v-ip">{{ show(item.params.ExternalIPAddress) }}</span>
              / {{ show(item.params.SubnetMask) }}
            </span>
          </div>
          <div class="wan-row">
            <span class="k">网关:</span>
            <span class="v">{{ show(item.params.DefaultGateway) }}</span>
          </div>
          <div v-if="item.params.UserName" class="wan-row">
            <span class="k">拨号账号:</span>
            <span class="v">{{ show(item.params.UserName) }}</span>
          </div>
          <div class="wan-row diag-row">
            <span class="k">输入IP或域名:</span>
            <el-input
              v-model="item._host"
              size="mini"
              placeholder="www.baidu.com"
              style="width:180px"
              @keyup.enter.native="doPing(item)"
            />
            <el-button
              type="success"
              size="mini"
              :loading="pingingPath === item.path"
              @click="doPing(item)"
            >诊断</el-button>
          </div>
        </div>
        <el-collapse class="more-collapse">
          <el-collapse-item title="全部参数">
            <div v-for="(value, name) in item.params" :key="name" class="all-param-row">
              <span class="k">{{ name }}</span>
              <span class="v">{{ display(value) }}</span>
            </div>
          </el-collapse-item>
        </el-collapse>
      </el-card>
    </template>
    <el-empty
      v-else
      :description="collecting ? '采集中，设备回应后自动显示' : '暂无 WAN 数据，点击右上角重新采集'"
      :image-size="60"
    />

    <!-- ============ LAN 网口卡片 ============ -->
    <div class="section-title">
      LAN 网口（已插线 {{ clientStats.lanPortCount }}/{{ lanItems.length }}<template v-if="clientStats.lanHostCount > 0">，有线终端 {{ clientStats.lanHostCount }} 台</template>）
    </div>
    <div v-if="lanItems.length" class="lan-bar">
      <div
        v-for="item in lanItems"
        :key="item.path"
        class="lan-chip"
        :class="{ 'lan-up': item.connected }"
        :title="'MAC: ' + (item.mac || '-')"
      >
        <svg class="lan-icon" viewBox="0 0 24 24" xmlns="http://www.w3.org/2000/svg">
          <rect x="3" y="8" width="18" height="11" rx="1.5" fill="none" stroke="currentColor" stroke-width="1.8" />
          <line x1="7" y1="8" x2="7" y2="4" stroke="currentColor" stroke-width="1.5" />
          <line x1="12" y1="8" x2="12" y2="4" stroke="currentColor" stroke-width="1.5" />
          <line x1="17" y1="8" x2="17" y2="4" stroke="currentColor" stroke-width="1.5" />
        </svg>
        <div class="lan-label">{{ item.name || ('LAN' + item.instance) }}</div>
        <div class="lan-status">{{ item.connected ? '已连接' : '未连接' }}</div>
      </div>
    </div>
    <el-empty
      v-else
      :description="collecting ? '采集中，设备回应后自动显示' : '未采集到网口信息，点击右上角重新采集'"
      :image-size="60"
    />

    <!-- ============ WLAN 卡片：按频段分成 2.4G / 5.8G 上下两行 ============ -->
    <template v-if="wifiItems.length">
      <div class="section-title">WLAN（{{ wifiItems.length }} 个 SSID，共 {{ clientStats.wifiCount }} 终端）</div>
      <div class="wifi-band-row">
        <span class="wifi-band-label">2.4G:</span>
        <div class="wifi-bar">
          <template v-if="wifi24Items.length">
            <div v-for="item in wifi24Items" :key="item.path" class="wifi-chip">
              <span class="wifi-ssid">{{ show(item.ssid) }}</span>
              <i v-if="item.encrypted" class="el-icon-lock" />
              <span class="wifi-clients">{{ wifiClientCount(item) }} 终端</span>
              <span :class="item.up ? 'status-ok' : 'status-bad'">{{ item.statusText }}</span>
            </div>
          </template>
          <span v-else class="wifi-band-empty">-</span>
        </div>
      </div>
      <div class="wifi-band-row">
        <span class="wifi-band-label">5.8G:</span>
        <div class="wifi-bar">
          <template v-if="wifi58Items.length">
            <div v-for="item in wifi58Items" :key="item.path" class="wifi-chip">
              <span class="wifi-ssid">{{ show(item.ssid) }}</span>
              <i v-if="item.encrypted" class="el-icon-lock" />
              <span class="wifi-clients">{{ wifiClientCount(item) }} 终端</span>
              <span :class="item.up ? 'status-ok' : 'status-bad'">{{ item.statusText }}</span>
            </div>
          </template>
          <span v-else class="wifi-band-empty">-</span>
        </div>
      </div>
    </template>

    <!-- ============ 下挂在线终端明细（Hosts 表） ============ -->
    <template v-if="hostItems.length">
      <div class="section-title">
        下挂在线终端（共 {{ hostItems.length }} 台：WiFi {{ hostWifiCount }} / LAN {{ hostLanCount }}）
      </div>
      <el-table :data="hostItems" size="mini" border class="host-table">
        <el-table-column label="接入方式" width="128">
          <template slot-scope="{ row }">
            <el-tag size="mini" :type="row.type === 'wifi' ? 'success' : (row.type === 'lan' ? 'primary' : 'info')">
              {{ row.type === 'wifi' ? 'WiFi' : (row.type === 'lan' ? 'LAN' : '其他') }}
            </el-tag>
            <span class="host-port">{{ row.portLabel || '-' }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="hostName" label="终端名称" min-width="120" show-overflow-tooltip>
          <template slot-scope="{ row }">{{ row.hostName || '-' }}</template>
        </el-table-column>
        <el-table-column prop="ip" label="IP 地址" width="126">
          <template slot-scope="{ row }">{{ row.ip || '-' }}</template>
        </el-table-column>
        <el-table-column prop="mac" label="MAC 地址" width="145">
          <template slot-scope="{ row }">{{ row.mac || '-' }}</template>
        </el-table-column>
      </el-table>
    </template>
    <div v-else-if="clientStats.lanPortCount > 0 && !clientStats.hostTableAvailable" class="host-bridge-tip">
      当前设备未上报 Hosts 终端表（纯桥接口或固件未开放），LAN 连接数按物理插线网口统计。
    </div>

    <!-- ============ SIP 卡片 ============ -->
    <template v-if="sipItems.length">
      <div class="section-title">SIP 语音（{{ sipItems.length }}）</div>
      <div class="wifi-bar">
        <div v-for="item in sipItems" :key="item.path" class="wifi-chip">
          <i :class="item.registered ? 'el-icon-phone status-ok' : 'el-icon-phone-outline status-bad'" />
          <span class="wifi-ssid">{{ show(item.number) }}</span>
          <span :class="item.registered ? 'status-ok' : 'status-bad'">{{ show(item.statusText) }}</span>
          <span class="wifi-clients">{{ show(item.server) }}</span>
        </div>
      </div>
    </template>

    <!-- 单条 WAN 连接修改弹窗：就地修改，不影响其他 WAN，端口绑定自动跨 WAN 互斥解绑 -->
    <el-dialog
      :title="'修改 WAN 连接 - ' + wanEditForm.title"
      :visible.sync="wanEditVisible"
      width="620px"
      top="6vh"
      append-to-body
    >
      <el-form label-width="110px" size="small">
        <el-form-item label="连接路径">
          <span class="sn-text">{{ wanEditForm.path }}</span>
        </el-form-item>
        <el-form-item label="启用状态">
          <el-switch v-model="wanEditForm.enabled" active-text="启用" inactive-text="停用" />
        </el-form-item>
        <el-form-item label="业务模式">
          <el-select v-model="wanEditForm.serviceList" filterable allow-create placeholder="选择或输入业务模式" style="width:100%">
            <el-option label="INTERNET" value="INTERNET" />
            <el-option label="IPTV" value="IPTV" />
            <el-option label="VOIP" value="VOIP" />
            <el-option label="OTHER" value="OTHER" />
            <el-option label="INTERNET,IPTV" value="INTERNET,IPTV" />
            <el-option label="INTERNET,VOIP" value="INTERNET,VOIP" />
          </el-select>
        </el-form-item>
        <el-form-item label="VLAN ID">
          <el-input v-model="wanEditForm.vlanId" placeholder="1~4094，填 0 或留空表示无 VLAN" />
        </el-form-item>
        <el-form-item label="802.1p 优先级">
          <el-input v-model="wanEditForm.vlanPriority" placeholder="0~7，留空表示不修改" />
        </el-form-item>
        <el-form-item label="绑定端口">
          <el-checkbox-group v-model="wanEditForm.bindPorts" :disabled="wanEditInitial.bindPortsLocked">
            <div class="wan-bind-group">
              <span class="wan-bind-label">LAN</span>
              <el-checkbox v-for="n in 8" :key="'LAN' + n" :label="'LAN' + n" />
            </div>
            <div class="wan-bind-group">
              <span class="wan-bind-label">SSID</span>
              <el-checkbox v-for="n in 8" :key="'SSID' + n" :label="'SSID' + n" />
            </div>
          </el-checkbox-group>
          <div v-if="wanEditInitial.bindPortsLocked" class="wan-bind-hint">该连接存在无法识别的绑定，暂不支持在此修改端口</div>
        </el-form-item>
        <el-form-item label="IP 协议">
          <el-select v-model="wanEditForm.ipProtocol" clearable placeholder="不修改" style="width:100%">
            <el-option label="IPv4" value="IPv4" />
            <el-option label="IPv6" value="IPv6" />
            <el-option label="IPv4/IPv6" value="IPv4/IPv6" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="!wanEditForm.bridge" label="开启 NAT">
          <el-switch v-model="wanEditForm.natEnabled" active-text="开启" inactive-text="关闭" />
        </el-form-item>
        <el-form-item label="MTU / MRU">
          <el-input v-model="wanEditForm.mtu" placeholder="如 1500 或 1492，留空表示不修改" />
        </el-form-item>
        <el-form-item label="组播 VLAN">
          <el-input v-model="wanEditForm.multicastVlan" placeholder="留空或 0 表示不启用组播 VLAN" />
        </el-form-item>
        <template v-if="wanEditForm.isPppoe">
          <el-form-item label="拨号账号">
            <el-input v-model="wanEditForm.username" placeholder="留空表示不修改" />
          </el-form-item>
          <el-form-item label="新拨号密码">
            <el-input v-model="wanEditForm.password" type="password" show-password placeholder="留空表示不修改原密码" />
          </el-form-item>
        </template>
        <template v-if="!wanEditForm.bridge && !wanEditForm.isPppoe && wanEditForm.isStatic">
          <el-form-item label="静态 IP">
            <el-input v-model="wanEditForm.externalIp" placeholder="留空表示不修改" />
          </el-form-item>
          <el-form-item label="子网掩码">
            <el-input v-model="wanEditForm.subnetMask" placeholder="如 255.255.255.0" />
          </el-form-item>
          <el-form-item label="默认网关">
            <el-input v-model="wanEditForm.defaultGateway" placeholder="留空表示不修改" />
          </el-form-item>
        </template>
      </el-form>
      <span slot="footer">
        <el-button @click="wanEditVisible = false">取消</el-button>
        <el-button type="primary" :loading="wanEditSubmitting" @click="submitWanEdit">下发修改</el-button>
      </span>
    </el-dialog>
  </div>
</template>

<script>
import { fetchDeviceBusiness, collectDeviceBusiness, pingDiagnostics, updateDeviceWan, deleteDeviceWan } from '@/api/device'
import { buildWanUpdatePayload, parseWanBindings } from '@/utils/wanEditPayload'

// 后端每 5 分钟自动刷新一次 LAN 网口状态，这里按 1 分钟回读业务快照：
// 页面开着就能看到网口插拔变化，不必手动点「重新采集」
const AUTO_REFRESH_MS = 60000

export default {
  name: 'DeviceBusinessPanel',
  props: {
    sn: { type: String, required: true }
  },
  data() {
    return {
      loading: false,
      loadSeq: 0,
      collecting: false,
      summary: {},
      pingingPath: '',
      wanOperatingPath: '',
      wanEditVisible: false,
      wanEditSubmitting: false,
      wanEditInitial: {},
      wanEditForm: {
        path: '',
        title: '',
        bridge: false,
        isPppoe: false,
        isStatic: false,
        enabled: true,
        serviceList: '',
        vlanId: '',
        vlanPriority: '',
        bindPorts: [],
        ipProtocol: '',
        natEnabled: true,
        mtu: '',
        multicastVlan: '',
        username: '',
        password: '',
        externalIp: '',
        subnetMask: '',
        defaultGateway: ''
      },
      refreshTimer: null
    }
  },
  computed: {
    canDeviceManage() {
      return typeof this.$has === 'function' ? this.$has('device:update') : false
    },
    wanItems() { return this.summary.wan || [] },
    // 详情页保留设备全部 WiFi 能力：启用的、未启用的都列出来，不做过滤
    wifiItems() { return this.summary.wifi || [] },
    // 频段由后端判定：RFBand → 频段参数 → 制式列表 → SSID 名 → 实例号，前端只按结果分行
    wifi24Items() {
      return this.wifiItems.filter(item => item.band === '2.4G')
    },
    wifi58Items() {
      return this.wifiItems.filter(item => item.band === '5.8G')
    },
    lanItems() { return this.summary.lan || [] },
    hostItems() { return this.summary.hosts || [] },
    hostWifiCount() { return this.hostItems.filter(h => h.type === 'wifi').length },
    hostLanCount() { return this.hostItems.filter(h => h.type === 'lan').length },
    clientStats() {
      const s = this.summary.clientStats
      if (s && typeof s === 'object') {
        return {
          wifiCount: Number(s.wifiCount) || 0,
          lanHostCount: Number(s.lanHostCount) || 0,
          lanPortCount: Number(s.lanPortCount) || 0,
          lanTotalPorts: Number(s.lanTotalPorts) || this.lanItems.length,
          lanCount: Number(s.lanCount) || 0,
          hostTableAvailable: Boolean(s.hostTableAvailable),
          lanModeHint: s.lanModeHint || 'ports'
        }
      }
      const wifiCount = this.wifiItems.reduce((acc, w) => acc + this.wifiClientCount(w), 0)
      const lanPortCount = this.lanItems.filter(l => l.connected).length
      return {
        wifiCount,
        lanHostCount: 0,
        lanPortCount,
        lanTotalPorts: this.lanItems.length,
        lanCount: lanPortCount,
        hostTableAvailable: false,
        lanModeHint: 'ports'
      }
    },
    clientSummaryText() {
      const c = this.clientStats
      const lanDetail = c.lanHostCount > 0
        ? `LAN ${c.lanCount} 台（网口插线 ${c.lanPortCount}/${c.lanTotalPorts}）`
        : `LAN ${c.lanCount} 口（已插线 ${c.lanPortCount}/${c.lanTotalPorts}）`
      return `WiFi ${c.wifiCount} 台 / ${lanDetail}`
    },
    sipItems() { return this.summary.sip || [] },
    devTitle() {
      // OUI 前 6 位 + SN 由后端拼好，前端不再自己切片
      return this.summary.title || this.sn
    },
    deviceRows() {
      // 按参考图顺序：运行时长 / 注册时间 / 最近上报 / 上报 IP / 连接终端
      return [
        { label: '运行时长', value: this.summary.uptimeText || '-', strong: false },
        { label: '注册时间', value: this.formatTs(this.summary.registerTime), strong: false },
        { label: '最近上报', value: this.formatTs(this.summary.lastContactTime), strong: false },
        { label: '上报IP', value: this.summary.ip || '-', strong: true },
        { label: '连接终端', value: this.clientSummaryText, strong: true }
      ]
    },
    message() {
      if (this.summary.collectStatus === 'empty') {
        return this.summary.message || '能力树为空，请先在设备详情页做能力树采集'
      }
      if (this.summary.collectStatus === 'timeout') {
        return '设备未在时限内全部回应，以下是已刷新到的部分结果'
      }
      if (this.summary.collectStatus === 'fail') {
        return '设备采集失败，展示的是库里最近一次的快照'
      }
      return ''
    },
    messageType() {
      const map = { empty: 'warning', timeout: 'warning', fail: 'error' }
      return map[this.summary.collectStatus] || 'info'
    }
  },
  watch: {
    sn() {
      this.summary = {}
      this.load()
    }
  },
  created() {
    this.load()
    // 页面不可见时不回读，省掉无意义请求；切回来下一轮自动补上
    this.refreshTimer = setInterval(() => {
      if (!document.hidden && !this.loading && !this.collecting) {
        this.reload()
      }
    }, AUTO_REFRESH_MS)
  },
  beforeDestroy() {
    this.loadSeq++
    if (this.refreshTimer) {
      clearInterval(this.refreshTimer)
      this.refreshTimer = null
    }
  },
  methods: {
    // 地址协议徽标配色：单栈 IPv4 绿色，IPv6-only 橙色，双栈灰色
    ipTagType(protocol) {
      if (protocol === 'IPv6') return 'warning'
      if (protocol === 'IPv4+IPv6') return 'info'
      return 'success'
    },
    isTr069Wan(item) {
      if (!item) return false
      const svc = String(item.service || '').toUpperCase()
      const title = String(item.title || '').toUpperCase()
      return svc.includes('TR069') || title.includes('TR069')
    },
    openWanEdit(item) {
      const params = (item && item.params) || {}
      const { bindPorts, bindPortsLocked } = parseWanBindings(item && item.bindPorts)
      const path = String((item && item.path) || '')
      const isPppoe = path.includes('WANPPPConnection.') || String((item && item.connMode) || '').toUpperCase() === 'PPP'
      const addrType = String((item && item.addrType) || '').toUpperCase()
      const rawProto = String((item && item.ipProtocol) || '')
      const ipProtocol = rawProto === 'IPv4+IPv6' ? 'IPv4/IPv6' : rawProto
      const rawMv = params.X_CMCC_MulticastVlan || params.X_CT_COM_MulticastVlan || params['X_CT-COM_MulticastVlan'] ||
        params['X_CU-COM_MulticastVlan'] || params.X_HW_MultiCastVLAN || params.MulticastVlan || ''
      const mvStr = String(rawMv || '').trim()
      const multicastVlan = (!mvStr || mvStr === '-1' || mvStr === '4294967295') ? '' : mvStr
      const enRaw = params.Enable
      const enabled = enRaw === undefined ? true : (String(enRaw) === '1' || String(enRaw).toLowerCase() === 'true')
      this.wanEditForm = {
        path,
        title: (item && item.title) || path,
        bridge: !!(item && item.bridge),
        isPppoe,
        isStatic: addrType === 'STATIC',
        enabled,
        serviceList: (item && item.service) || '',
        vlanId: (item && item.vlanId && item.vlanId !== '-1') ? String(item.vlanId) : '',
        vlanPriority: '',
        bindPorts,
        ipProtocol,
        natEnabled: item && item.natEnabled !== undefined ? !!item.natEnabled : !item.bridge,
        mtu: item && item.mtu ? String(item.mtu) : '',
        multicastVlan,
        username: params.Username || params.UserName || '',
        password: '',
        externalIp: addrType === 'STATIC' ? (params.ExternalIPAddress || '') : '',
        subnetMask: addrType === 'STATIC' ? (params.SubnetMask || '') : '',
        defaultGateway: addrType === 'STATIC' ? (params.DefaultGateway || '') : ''
      }
      this.wanEditInitial = { ...this.wanEditForm, bindPorts: [...bindPorts], bindPortsLocked }
      this.wanEditVisible = true
    },
    async submitWanEdit() {
      const f = this.wanEditForm
      if (!this.sn || !f.path) return
      const payload = buildWanUpdatePayload(this.wanEditInitial, f)
      if (Object.keys(payload).length === 1) {
        this.$message.info('未修改任何内容')
        return
      }
      this.wanEditSubmitting = true
      try {
        const res = await updateDeviceWan(this.sn, payload)
        const d = (res && res.data) || {}
        if (d.success === false) {
          this.$message.error('修改失败：' + (d.error || '设备拒绝参数下发'))
          return
        }
        this.$message.success('WAN 连接修改成功')
        this.wanEditVisible = false
        await this.reload()
        this.refreshLive()
      } catch (e) {
        this.$message.error('修改失败：' + ((e && e.message) || ''))
      } finally {
        this.wanEditSubmitting = false
      }
    },
    confirmDeleteWan(item) {
      if (!this.sn || !item || !item.path) return
      if (this.isTr069Wan(item)) {
        this.$message.warning('TR069 管理通道不可删除')
        return
      }
      this.$confirm('确认删除 WAN 连接「' + (item.title || item.path) + '」？删除后不影响其他 WAN 连接。', '删除 WAN 连接', {
        type: 'warning'
      }).then(async() => {
        this.wanOperatingPath = item.path
        try {
          const res = await deleteDeviceWan(this.sn, item.path)
          const d = (res && res.data) || {}
          if (d.success === false) {
            this.$message.error('删除失败：' + (d.error || '设备拒绝删除'))
            return
          }
          this.$message.success('已删除 WAN 连接「' + (item.title || item.path) + '」')
          await this.reload()
          this.refreshLive()
        } catch (e) {
          this.$message.error('删除失败：' + ((e && e.message) || ''))
        } finally {
          this.wanOperatingPath = ''
        }
      }).catch(() => {})
    },
    display(value) {
      return value === undefined || value === null || value === '' ? '-' : value
    },
    show(value, fallback) {
      const v = this.display(value)
      return v === '-' ? (fallback || '-') : v
    },
    wifiClientCount(item) {
      if (!item) return 0
      if (item.clientCount !== undefined && item.clientCount !== null) {
        const n = Number(item.clientCount)
        return Number.isFinite(n) && n >= 0 ? n : 0
      }
      const raw = item.params && item.params.TotalAssociations
      const n = Number(raw)
      return Number.isFinite(n) && n >= 0 ? n : 0
    },
    // 诊断 = 下发 IPPing 诊断对象，设备执行后把结果写回诊断参数
    async doPing(item) {
      const host = (item._host || '').trim()
      if (!host) {
        this.$message.warning('请输入要诊断的 IP 或域名')
        return
      }
      this.pingingPath = item.path
      try {
        // 诊断对象的挂载位置在 TR-098 与 TR-181 下完全不同，由后端按设备数据模型选；
        // 页面只提交目标地址，不再自己拼 CWMP 报文
        await pingDiagnostics(this.sn, host)
        this.$message.success(
          '诊断指令已下发，设备将对 ' + host + ' 发起 4 次 ping；设备执行完成后可在下次上报里读到结果')
      } catch (e) {
        this.$message.error('诊断下发失败：' + (e.message || ''))
      } finally {
        this.pingingPath = ''
      }
    },
    async load() {
      const seq = ++this.loadSeq
      const sn = this.sn
      this.collecting = false
      this.loading = true
      try {
        const res = await fetchDeviceBusiness(sn)
        if (seq !== this.loadSeq || sn !== this.sn) return
        this.summary = res.data || {}
      } finally {
        if (seq === this.loadSeq && sn === this.sn) this.loading = false
      }
      // 打开面板即向设备要实时值：MySQL 只是设备离线后的兜底缓存，点开就要最新的
      // WAN/WIFI/SIP。在线时读回自动覆盖；离线/超时保持库内快照，页面不闪空
      if (seq === this.loadSeq && sn === this.sn) this.refreshLive()
    },
    // 实时读设备（含 WAN 实例盲探），失败静默——继续显示库内快照
    async refreshLive() {
      const seq = ++this.loadSeq
      const sn = this.sn
      this.loading = false
      this.collecting = false
      try {
        const res = await collectDeviceBusiness(sn)
        if (seq !== this.loadSeq || sn !== this.sn) return
        if (res && res.data) {
          this.summary = res.data
        }
      } catch (e) {
        // 静默失败：实时刷新拿不到就先用快照，不弹错打扰看页面的人
      }
    },
    // 定时回读：不置 loading（避免整页闪一下），失败也不弹提示，下一轮继续
    async reload() {
      const seq = ++this.loadSeq
      const sn = this.sn
      this.loading = false
      this.collecting = false
      try {
        const res = await fetchDeviceBusiness(sn)
        if (seq !== this.loadSeq || sn !== this.sn) return
        this.summary = res.data || {}
      } catch (e) {
        // 静默失败：定时刷新不该打扰正在看页面的人
      }
    },
    async collect() {
      const seq = ++this.loadSeq
      const sn = this.sn
      this.loading = false
      this.collecting = true
      try {
        const res = await collectDeviceBusiness(sn)
        if (seq !== this.loadSeq || sn !== this.sn) return
        this.summary = res.data || {}
        if (this.summary.collectStatus === 'success') {
          this.$message.success('业务参数已刷新')
        }
        this.$emit('collected', this.summary)
      } catch (e) {
        if (seq !== this.loadSeq || sn !== this.sn) return
        this.$message.error('采集失败：' + (e.message || ''))
      } finally {
        if (seq === this.loadSeq && sn === this.sn) this.collecting = false
      }
    },
    formatTime(value) {
      if (!value) return '从未采集'
      return String(value).replace('T', ' ')
    },
    formatTs(value) {
      if (!value) return '未记录'
      return String(value).replace('T', ' ')
    }
  }
}
</script>

<style scoped>
.biz-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 8px;
}
.biz-meta {
  color: #909399;
  font-size: 12px;
}
.biz-alert {
  margin-bottom: 8px;
}
/* ---- 设备信息卡 ---- */
.dev-card {
  border: 1px solid #d7e7d0;
  background: #f4faf1;
  border-radius: 4px;
  margin-bottom: 12px;
}
.dev-card-title {
  font-weight: 600;
  color: #303133;
  padding: 8px 14px;
  border-bottom: 1px solid #e3efd9;
}
.dev-card-body {
  display: flex;
  flex-wrap: wrap;
  padding: 8px 14px;
}
.dev-row {
  width: 50%;
  padding: 3px 0;
  font-size: 13px;
}
.dev-row .k {
  color: #67a04e;
  margin-right: 8px;
}
.dev-row .v {
  color: #303133;
  word-break: break-all;
}
.v-strong {
  font-weight: 600;
}
/* ---- WAN 卡片 ---- */
.section-title {
  font-weight: 600;
  color: #303133;
  margin: 14px 0 8px;
}
.wan-card {
  margin-bottom: 10px;
}
.wan-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
}
.wan-head-left {
  display: flex;
  align-items: center;
  gap: 10px;
}
.wan-head-actions {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.wan-del-btn {
  color: #f56c6c;
}
.sn-text {
  font-family: monospace;
  color: #606266;
  word-break: break-all;
}
.wan-bind-group {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 4px;
}
.wan-bind-label {
  display: inline-block;
  width: 38px;
  color: #606266;
  font-weight: 600;
}
.wan-bind-hint {
  color: #909399;
  font-size: 12px;
  line-height: 1.5;
}
.wan-name {
  font-weight: 600;
  color: #2f7d32;
}
.status-ok {
  color: #67c23a;
  font-size: 12px;
}
.status-bad {
  color: #f56c6c;
  font-size: 12px;
}
.wan-row {
  display: flex;
  padding: 5px 0;
  border-bottom: 1px solid #f2f6fc;
  font-size: 13px;
  align-items: center;
}
.wan-row .k {
  width: 150px;
  flex-shrink: 0;
  color: #67a04e;
}
.wan-row .v {
  color: #303133;
}
.v-ip {
  color: #2f7d32;
  font-weight: 600;
}
.diag-row {
  border-bottom: none;
  margin-top: 6px;
}
.more-collapse {
  border-top: 1px solid #ebeef5;
  margin-top: 6px;
}
.all-param-row {
  display: flex;
  padding: 2px 0;
  font-size: 12px;
  border-bottom: 1px dashed #ebeef5;
}
.all-param-row .k {
  width: 260px;
  color: #909399;
  flex-shrink: 0;
}
.all-param-row .v {
  color: #303133;
  word-break: break-all;
}
/* ---- WLAN / SIP 状态条 ---- */
.wifi-band-row {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  margin-bottom: 6px;
}
.wifi-band-label {
  width: 46px;
  flex-shrink: 0;
  color: #2f7d32;
  font-size: 13px;
  font-weight: 600;
  line-height: 32px;
}
.wifi-band-empty {
  color: #909399;
  font-size: 13px;
  line-height: 32px;
}
.wifi-bar {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.wifi-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  border: 1px solid #d7e7d0;
  background: #f4faf1;
  border-radius: 4px;
  padding: 6px 12px;
  font-size: 13px;
  color: #303133;
}
.wifi-band {
  font-weight: 600;
  color: #2f7d32;
}
.wifi-ssid {
  font-weight: 600;
}
.wifi-clients {
  color: #909399;
  font-size: 12px;
}
/* ---- LAN 网口 ---- */
.lan-bar {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
}
.lan-chip {
  display: inline-flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  width: 90px;
  padding: 10px 0;
  border: 1px solid #dcdfe6;
  border-radius: 6px;
  background: #f5f7fa;
  color: #909399;
  transition: all .2s;
}
.lan-chip.lan-up {
  border-color: #67c23a;
  background: #f0f9eb;
  color: #67c23a;
}
.lan-icon {
  width: 28px;
  height: 28px;
  margin-bottom: 4px;
}
.lan-label {
  font-size: 13px;
  font-weight: 600;
}
.lan-status {
  font-size: 11px;
  margin-top: 2px;
}
.host-table {
  margin-bottom: 8px;
}
.host-port {
  margin-left: 6px;
  font-size: 12px;
  color: #606266;
}
.host-bridge-tip {
  margin-top: 8px;
  font-size: 12px;
  color: #909399;
}
</style>
