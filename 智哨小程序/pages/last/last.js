const api = require('../../utils/api.js');
const util = require('../../utils/util.js');
const app = getApp();

Page({
  data: {
    stations: [], from: '', to: '', time: '22:30', fromIdx: 0, toIdx: 0,
    bw: null, ld: null, fallback: null, actions: [], fbState: '', loading: false
  },
  onLoad() {
    const g = app.globalData;
    this.setData({ stations: g.stations.length ? g.stations : [], from: g.from, to: g.to, time: g.time }, () => this.syncIdx());
    this.loadStations();
    this.search();
  },
  loadStations() {
    api.stationNames().then(list => {
      this.setData({ stations: list }, () => this.syncIdx());
      app.globalData.stations = list;
    }).catch(() => {});
  },
  syncIdx() {
    const s = this.data.stations;
    const fi = s.indexOf(this.data.from), ti = s.indexOf(this.data.to);
    this.setData({ fromIdx: fi >= 0 ? fi : 0, toIdx: ti >= 0 ? ti : 0 });
  },
  onFrom(e) { this.setData({ from: this.data.stations[e.detail.value] }); },
  onTo(e) { this.setData({ to: this.data.stations[e.detail.value] }); },
  onTime(e) { this.setData({ time: e.detail.value }); },
  search() {
    const p = { from: this.data.from, to: this.data.to, time: this.data.time, date: util.today() };
    app.globalData.from = p.from; app.globalData.to = p.to; app.globalData.time = p.time;
    this.setData({ loading: true });
    Promise.all([
      api.get('/api/boarding-window', Object.assign({}, p, { deviceId: api.deviceId() })).catch(() => null),
      api.get('/api/latest-departure', p).catch(() => null),
      api.get('/api/fallback', p).catch(() => null)
    ]).then(([bw, ld, fallback]) => {
      this.setData({ bw, ld, fallback, loading: false });
      this.loadActions();
    });
  },
  loadActions() {
    api.get('/api/boarding-window/actions', { deviceId: api.deviceId(), limit: 10 })
      .then(d => this.setData({ actions: d || [] })).catch(() => {});
  },
  doAction(e) {
    const actionType = e.currentTarget.dataset.act;
    api.post('/api/boarding-window/action', {
      actionType, deviceId: api.deviceId(), from: this.data.from, to: this.data.to,
      tripId: this.data.bw && this.data.bw.tripId, detail: '微信小程序闭环动作'
    }).then(() => {
      util.toast('动作已落库', 'success');
      this.loadActions();
    }).catch(err => util.toast(util.errMsg(err)));
  },
  completeAction(e) {
    const actionNo = e.currentTarget.dataset.no;
    api.put('/api/boarding-window/action/' + encodeURIComponent(actionNo) + '/status', {
      status: 'COMPLETED', deviceId: api.deviceId()
    }).then(() => {
      util.toast('已标记完成', 'success');
      this.loadActions();
    }).catch(err => util.toast(util.errMsg(err)));
  },
  feedback(e) {
    const result = e.currentTarget.dataset.result;
    api.post('/api/feedback', {
      deviceId: api.deviceId(), from: this.data.from, to: this.data.to,
      result, reason: '微信小程序回填', date: util.today()
    }).then(() => {
      this.setData({ fbState: '已记录「' + (result === 'caught' ? '赶上了' : '没赶上') + '」，将用于模型校准' });
      util.toast('感谢反馈', 'success');
    }).catch(err => util.toast(util.errMsg(err)));
  }
});
