const api = require('../../utils/api.js');
const util = require('../../utils/util.js');
const app = getApp();

Page({
  data: { q: '', msgs: [], thinking: false, sid: '' },
  onLoad() {
    this.setData({ sid: 'mp-' + api.deviceId() });
  },
  onInput(e) { this.setData({ q: e.detail.value }); },
  send() {
    const question = (this.data.q || '').trim();
    if (!question || this.data.thinking) return;
    const msgs = this.data.msgs.concat([{ role: 'me', text: question }]);
    this.setData({ q: '', msgs, thinking: true });
    api.get('/api/ai/chat', {
      q: question, from: app.globalData.from, to: app.globalData.to,
      date: util.today(), sid: this.data.sid
    }).then(d => {
      const note = (d.intent && d.intent.kind) ? ('意图 ' + d.intent.kind + ' · ' + (d.engine || '')) : '';
      this.setData({
        msgs: this.data.msgs.concat([{ role: 'bot', text: d.answer || '未获取到答案', note }]),
        thinking: false, sid: d.sessionId || this.data.sid
      });
    }).catch(e => {
      this.setData({
        msgs: this.data.msgs.concat([{ role: 'bot', text: util.errMsg(e), note: '连接异常' }]),
        thinking: false
      });
    });
  }
});
