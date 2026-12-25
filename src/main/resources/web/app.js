'use strict';
const $ = selector => document.querySelector(selector);
const form = $('#configuration');
let configuration;
let mqttRevision;
let mqttDirty = false;
let dirty = false;
let busy = false;
let authenticated = false;
const messages = {
  unauthorized: '访问令牌不正确，请检查后重新连接。',
  configuration_busy: '打印机正在处理请求，请稍后重新保存。',
  configuration_conflict: '配置已被其他页面或文件修改。请先记录当前修改，再重新加载。',
  invalid_configuration: '配置不合法，请检查 ID、地址和端口。',
  printer_unavailable: '无法查询打印机，请检查地址、网络和设备状态。',
  printer_busy: '打印机正在处理其他请求，请稍后查询。',
  internal_error: '服务处理失败，请检查配置文件写入权限后重试。'
};
function message(text, error = false) {
  $('#message').textContent = text;
  $('#message').className = error ? 'error' : '';
}
async function request(path, options = {}) {
  const headers = {'Content-Type': 'application/json'};
  if ($('#token').value) headers.Authorization = `Bearer ${$('#token').value}`;
  let response;
  try {
    response = await fetch(path, {...options, headers, signal: AbortSignal.timeout(70000)});
  } catch {
    throw new Error('连接中断或超时。保存结果可能未知，请重新连接服务确认。');
  }
  const payload = await response.json();
  if (!response.ok) {
    if (response.status === 401) { authenticated = false; $('#saved-state').textContent = '需要认证'; }
    throw new Error(messages[payload.code] || payload.message || '请求失败，请稍后重试。');
  }
  return payload.data;
}
function setBusy(value) {
  busy = value;
  document.querySelectorAll('button').forEach(button => { button.disabled = value; });
}
function changed() {
  dirty = true;
  $('#changes').textContent = '有未保存的修改';
  $('#saved-state').textContent = '待保存';
}
function emptyState() {
  const empty = $('#rows').children.length === 0;
  $('#empty').hidden = !empty;
  $('.table-wrap').hidden = empty;
}
function addRow(printer = {id: '', host: '', port: 9100}) {
  const row = $('#row-template').content.firstElementChild.cloneNode(true);
  row.querySelector('.result').textContent = '设备状态未查询';
  row.querySelector('.id').value = printer.id;
  row.querySelector('.host').value = printer.host;
  row.querySelector('.port').value = printer.port;
  row.querySelector('.delete').addEventListener('click', () => {
    if (!confirm(`移除打印机“${row.querySelector('.id').value || '未命名'}”？保存后生效。`)) return;
    row.remove(); changed(); emptyState();
  });
  row.querySelector('.test').addEventListener('click', async () => {
    if (busy) return;
    const id = row.querySelector('.id').value;
    const saved = configuration.printers.find(printer => printer.id === id);
    if (!saved || saved.host !== row.querySelector('.host').value.trim() || saved.port !== row.querySelector('.port').valueAsNumber) {
      message('请先保存当前设备配置，再查询状态。', true); return;
    }
    setBusy(true);
    const output = row.querySelector('.result');
    output.textContent = '正在查询…';
    try {
      const status = await request(`/printers/${encodeURIComponent(id)}/status`);
      const labels = {paperOut:'缺纸',ribbonOut:'缺碳带',headOpen:'打印头打开',paused:'暂停',headTooHot:'打印头过热',receiveBufferFull:'接收缓冲区已满'};
      const alerts = Object.entries(labels).filter(([key]) => status[key]).map(([,label]) => label);
      output.textContent = status.ready ? '设备就绪，可以打印' : `设备未就绪：${alerts.join('、') || '请检查设备'}`;
    } catch (error) { output.textContent = error.message; }
    finally { setBusy(false); }
  });
  $('#rows').append(row);
  emptyState();
  return row;
}
function render(data) {
  configuration = data;
  $('#rows').replaceChildren();
  data.printers.forEach(addRow);
  $('#timeout').value = data.timeoutMs;
  $('#listener').textContent = `${data.server.host}:${data.server.port}`;
  form.hidden = false;
  emptyState();
  dirty = false;
  $('#changes').textContent = '配置已同步';
  $('#saved-state').textContent = '配置已读取';
}
async function load() {
  if (busy) return;
  if ((dirty || mqttDirty) && !confirm('重新加载会丢弃未保存的修改，是否继续？')) return;
  setBusy(true);
  try {
    render(await request('/api/config'));
    authenticated = true;
    await loadMqtt();
    message('已读取 Java 服务配置，尚未验证打印机连接。');
  } catch (error) { message(error.message, true); $('#saved-state').textContent = '服务访问失败'; }
  finally { setBusy(false); }
}
$('#access-form').addEventListener('submit', event => { event.preventDefault(); load(); });
$('#reload').addEventListener('click', load);
$('#token').addEventListener('input', () => { authenticated = false; });
$('#add').addEventListener('click', () => { const row = addRow(); changed(); row.querySelector('.id').focus(); });
form.addEventListener('input', event => {
  changed();
  const row = event.target.closest('tr');
  if (row) row.querySelector('.result').textContent = '配置已修改，请保存后重新查询';
});
form.addEventListener('submit', async event => {
  event.preventDefault();
  if (busy || !form.reportValidity()) return;
  if (!authenticated) { message('请先连接服务，再保存配置。', true); return; }
  const printers = [];
  const ids = new Set();
  for (const row of $('#rows').children) {
    const id = row.querySelector('.id').value.trim();
    const host = row.querySelector('.host').value.trim();
    if (ids.has(id)) { message(`打印机 ID“${id}”重复，请修改。`, true); row.querySelector('.id').focus(); return; }
    if (!/^[a-z0-9_-]{1,64}$/.test(id) || !/^(?:[A-Za-z0-9][A-Za-z0-9.:%_-]*|::[A-Fa-f0-9:]*)$/.test(host)) {
      message('请填写有效的打印机 ID 和主机地址，不要填写 http:// 或路径。', true); return;
    }
    ids.add(id);
    printers.push({id, host, port: row.querySelector('.port').valueAsNumber});
  }
  setBusy(true);
  $('#save').textContent = '正在保存…';
  try {
    const data = await request('/api/config', {method:'PUT', body:JSON.stringify({revision:configuration.revision, timeoutMs:$('#timeout').valueAsNumber, printers})});
    render(data);
    mqttRevision = data.revision;
    message('配置已保存并即时生效，无需重启。');
    $('#saved-state').textContent = '配置已保存 · 已生效';
  } catch (error) { message(error.message, true); }
  finally { setBusy(false); $('#save').textContent = '保存并生效'; }
});
window.addEventListener('beforeunload', event => { if (dirty || mqttDirty) { event.preventDefault(); event.returnValue = ''; } });
async function loadMqtt() {
  const mqtt = await request('/api/mqtt');
  mqttRevision = mqtt.revision;
  $('#mqtt-username').value = mqtt.username;
  $('#mqtt-password').value = '';
  $('#mqtt-password-state').textContent = mqtt.passwordConfigured ? '已保存密码（不回显）' : '未保存密码；未配置时可使用环境变量';
  $('#mqtt-enabled').value = mqtt.enabled ? 'true' : 'false';
  $('#mqtt-broker').value = mqtt.broker;
  $('#mqtt-client').value = mqtt.clientId;
  $('#mqtt-prefix').value = mqtt.topicPrefix;
  $('#mqtt-interval').value = mqtt.intervalSeconds;
  updateExamples();
  mqttDirty = false;
  $('#mqtt-message').textContent = '已读取已保存配置；不代表当前 Broker 连接状态。';
}
$('#mqtt-form').addEventListener('input', () => { mqttDirty = true; });
$('#mqtt-form').addEventListener('submit', async event => {
  event.preventDefault();
  if (busy || !$('#mqtt-form').reportValidity()) return;
  if (!authenticated || !mqttRevision) { message('请先读取服务配置。', true); return; }
  if (dirty) { message('请先保存设备配置或重新加载，再保存 MQTT。', true); return; }
  setBusy(true);
  try {
    await request('/api/mqtt', {method:'PUT', body:JSON.stringify({revision:mqttRevision,
      username:$('#mqtt-username').value, password:$('#mqtt-password').value,
      enabled:$('#mqtt-enabled').value === 'true', broker:$('#mqtt-broker').value.trim(),
      clientId:$('#mqtt-client').value.trim(), topicPrefix:$('#mqtt-prefix').value.trim(),
      intervalSeconds:$('#mqtt-interval').valueAsNumber})});
    mqttDirty = false;
    render(await request('/api/config'));
    const saved = await request('/api/mqtt');
    mqttRevision = saved.revision;
    $('#mqtt-password').value = '';
    $('#mqtt-password-state').textContent = saved.passwordConfigured ? '已保存密码（不回显）' : '未保存密码';
    $('#mqtt-message').textContent = 'MQTT 配置已保存并应用，正在按新配置连接；不代表 Broker 已连接。';
  } catch (error) { $('#mqtt-message').textContent = error.message; }
  finally { setBusy(false); }
});
load();

function updateExamples() {
  const prefix = $('#mqtt-prefix').value || 'nova/zebra';
  const now = Date.now();
  $('#mqtt-examples').textContent = `服务在线
主题：${prefix}/bridge/availability
在线消息示例：\n${JSON.stringify({online:true}, null, 2)}\n离线消息示例：\n${JSON.stringify({online:false}, null, 2)}

状态订阅
主题：${prefix}/label-1/status
报文示例：
${JSON.stringify({printerId:'label-1',online:true,valid:true,ready:true,paperOut:false,collectedAt:now}, null, 2)}

命令发布（仅示例，不会自动发送）
主题：${prefix}/label-1/command
报文示例：
${JSON.stringify({jobId:'order-001-label-01',zpl:'^XA^FO30,30^A0N,30,30^FDNova Test^FS^XZ',expiresAt:now+60000}, null, 2)}

结果订阅
主题：${prefix}/label-1/result
报文示例：
${JSON.stringify({jobId:'order-001-label-01',printerId:'label-1',state:'sent',completionConfirmed:false,updatedAt:now}, null, 2)}`;
}
$('#mqtt-prefix').addEventListener('input', updateExamples);
