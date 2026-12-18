// The collection chooses a new timestamp inside each group. Supply only the corresponding
// external registration and local catalogue in the disposable candidate volume.
const assert = require('node:assert/strict')
const { DatabaseSync } = require('node:sqlite')
const newman = require('newman')
const db = new DatabaseSync('/runtime/app.db', { open: true })
db.exec('PRAGMA busy_timeout=10000')
const write = (sql, ...params) => {
  const result = db.prepare(sql).run(...params)
  assert.equal(result.changes, 1)
  return result.lastInsertRowid
}
const actions = []
let registered, local
const run = newman.run({
  collection: require('./collection.json'),
  envVar: [{key: 'qaPassword', value: process.env.QA_PASSWORD}],
  reporters: ['json'], reporter: {json: {export: '/report/data.json'}},
  timeoutRequest: 25000, timeoutScript: 10000, ignoreRedirects: true, silent: true
}, (error, summary) => {
  assert.ifError(error)
  assert(registered && local)
  for (const cleanup of actions.reverse()) cleanup()
  db.close()
  if (summary.run.failures.length) process.exitCode = 1
})
run.on('beforeRequest', (error, {item, request}) => {
  assert.ifError(error)
  if (request.method !== 'POST') return
  const group = item.parent().name
  const path = request.url.getPath()
  if (group === '设备批量写入与条件查询' && path === '/api/v1/device/insert') {
    assert(!registered)
    const asset = JSON.parse(request.body.raw).deviceId
    const [, id] = /^onvif-(qa-[0-9]{13})$/.exec(asset)
    // A legacy registration reserves this exact key, even when the local asset is absent.
    const endpoint = 'http://192.0.2.17/onvif/device_service'
    write('INSERT INTO tb_onvif_device (id,label,server_id,endpoint) VALUES (?,?,?,?)', id, 'QA Camera', 'qa', endpoint)
    actions.push(() => {
      assert.equal(db.prepare('SELECT COUNT(*) AS n FROM tb_device WHERE device_id=?').get(asset).n, 0)
      write('DELETE FROM tb_onvif_device WHERE id=? AND endpoint=?', id, endpoint)
    })
    // Pass only this synthetic create request to the complementary no-registration check.
    require('node:fs').writeFileSync('/runtime/asset-case', request.body.raw, {flag:'wx', mode:0o600})
    registered = true
  }
  if (group === '级联平台与通道绑定' && path === '/api/v1/cascade/channel') {
    assert(!local)
    const {localDeviceId: device, localChannelId: channel} = JSON.parse(request.body.raw)
    assert.match(device, /^3402000[0-9]{13}$/)
    assert.equal(channel, '3402001' + device.slice(7))
    const d = write('INSERT INTO tb_device (device_id,type,ip,port,server_ip) VALUES (?,?,?,?,?)',
      device, 1, '192.0.2.19', 5060, '127.0.0.1')
    const c = write('INSERT INTO tb_device_channel (device_id,channel_id) VALUES (?,?)', device, channel)
    actions.push(() => {
      assert.equal(db.prepare('SELECT COUNT(*) AS n FROM tb_cascade_channel WHERE local_device_id=?').get(device).n, 0)
      write('DELETE FROM tb_device_channel WHERE id=? AND device_id=? AND channel_id=?', c, device, channel)
      write('DELETE FROM tb_device WHERE id=? AND device_id=?', d, device)
    })
    local = true
  }
})
