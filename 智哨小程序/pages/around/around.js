const api = require('../../utils/api.js');
const util = require('../../utils/util.js');

Page({
  data: {
    stations: [], station: '', stIdx: 0, stInfo: null,
    exitText: '', facilityText: '', linkText: '',
    official: { items: [] }, user: null,
    channels: [], activeChannel: '1', messages: [], msgText: ''
  },
  onLoad() {
    this.setData({ user: api.userInfo() });
    api.stationNames().then(list => {
      this.setData({ stations: list, station: list.indexOf('春熙路') >= 0 ? '春熙路' : (list[0] || '') },
        () => this.syncIdx());
    }).catch(() => {});
    this.loadOfficial();
  },
  onShow() { this.setData({ user: api.userInfo() }); if (this.data.user) this.loadChannels(); },
  syncIdx() {
    const i = this.data.stations.indexOf(this.data.station);
    this.setData({ stIdx: i >= 0 ? i : 0 });
  },
  onStation(e) { this.setData({ station: this.data.stations[e.detail.value] }); },
  loadStation() {
    if (!this.data.station) return;
    api.get('/api/station/info', { name: this.data.station, date: util.today() }).then(d => {
      this.setData({
        stInfo: d,
        exitText: (d.exits || []).map(x => x.name + ' ' + (x.text || '')).join('；') || '—',
        facilityText: (d.facilities || []).join('、') || '—',
        linkText: (d.nightLinks || []).map(x => x.text).join('；')
      });
    }).catch(e => util.toast(util.errMsg(e)));
  },
  loadOfficial() {
    api.get('/api/lf/official').then(d => this.setData({ official: d || { items: [] } })).catch(() => {});
  },
  openOfficial(e) {
    const url = e.currentTarget.dataset.url;
    if (!url) { util.toast('请到官网核对详情'); return; }
    wx.setClipboardData({ data: url, success: () => util.toast('官网链接已复制，请在浏览器打开') });
  },
  goLogin() { wx.navigateTo({ url: '/pages/login/login' }); },
  loadChannels() {
    api.get('/api/lf/channels').then(d => this.setData({ channels: d.channels || [] })).catch(() => {});
    this.loadMessages();
  },
  joinChannel(e) {
    const key = e.currentTarget.dataset.key;
    api.postQ('/api/lf/join', { line: key }).then(() => {
      this.setData({ activeChannel: key });
      util.toast('已加入线路频道', 'success');
      this.loadChannels();
    }).catch(err => util.toast(util.errMsg(err)));
  },
  loadMessages() {
    api.get('/api/lf/messages', { line: this.data.activeChannel, limit: 30 })
      .then(d => this.setData({ messages: d.messages || [] })).catch(() => {});
  },
  onMsgInput(e) { this.setData({ msgText: e.detail.value }); },
  sendMsg() {
    const content = (this.data.msgText || '').trim();
    if (!content) { util.toast('请输入内容'); return; }
    api.postQ('/api/lf/message', { line: this.data.activeChannel, kind: 'help', content }).then(() => {
      this.setData({ msgText: '' });
      util.toast('已发布', 'success');
      this.loadMessages();
    }).catch(err => util.toast(util.errMsg(err)));
  }
});
