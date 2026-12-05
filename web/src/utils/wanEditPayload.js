export function parseWanBindings(raw) {
  const parts = (Array.isArray(raw) ? raw : String(raw || '').split(/[,，\s]+/))
    .map(value => String(value).trim().toUpperCase()).filter(Boolean)
  return {
    bindPorts: [...new Set(parts.filter(value => /^(LAN|SSID)\d+$/.test(value)))],
    bindPortsLocked: parts.some(value => !/^(LAN|SSID)\d+$/.test(value))
  }
}

const text = value => value == null ? '' : String(value).trim()

export function buildWanUpdatePayload(initial, form) {
  const payload = { path: form.path }
  const fields = ['vlanId', 'serviceList', 'vlanPriority', 'ipProtocol', 'mtu', 'multicastVlan']
  if (form.isPppoe) fields.push('username')
  if (!form.bridge && !form.isPppoe && form.isStatic) {
    fields.push('externalIp', 'subnetMask', 'defaultGateway')
  }
  fields.forEach(key => {
    if (text(form[key]) !== text(initial[key])) payload[key] = text(form[key])
  })
  if (!!form.enabled !== !!initial.enabled) payload.enabled = !!form.enabled
  if (!form.bridge && !!form.natEnabled !== !!initial.natEnabled) payload.natEnabled = !!form.natEnabled
  if (!initial.bindPortsLocked) {
    const before = parseWanBindings(initial.bindPorts).bindPorts.sort()
    const after = parseWanBindings(form.bindPorts).bindPorts.sort()
    if (JSON.stringify(before) !== JSON.stringify(after)) payload.bindPorts = after
  }
  if (form.isPppoe && form.password) payload.password = form.password
  return payload
}
