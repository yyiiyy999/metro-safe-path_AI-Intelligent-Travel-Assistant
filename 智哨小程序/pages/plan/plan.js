const api = require('../../utils/api.js');
const util = require('../../utils/util.js');
const app = getApp();

Page({
  data: {
    stations: [], from: '', to: '', atTime: '22:30', fromIdx: 0, toIdx: 0,
    mode: 'safe', modeLabel: '', modes: [], options: [], expandIdx: -1,
    fare: null, loading: false
  },
  onLoad(options) {
    const g = app.globalData;
    this.setData({
      stations: g.stations.length ? g.stations : [],
      from: g.from, to: g.to, atTime: g.time
    }, () => this.syncIdx());
    this.loadStations();
    if (options.tab === 'fare') this.calcFare();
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
  onTime(e) { this.setData({ atTime: e.detail.value }); },
  saveOD() { app.globalData.from = this.data.from; app.globalData.to = this.data.to; app.globalData.time = this.data.atTime; },
  switchMode(e) {
    this.setData({ mode: e.currentTarget.dataset.mode });
    this.search();
  },
  search() {
    this.saveOD();
    this.setData({ loading: true, fare: null });
    api.get('/api/plan/options', {
      from: this.data.from, to: this.data.to, atTime: this.data.atTime,
      date: util.today(), mode: this.data.mode, deviceId: api.deviceId()
    }).then(d => {
      const opts = (d.options || []).map(o => {
        const stops = o.stops || o.segStops || [];
        return Object.assign({}, o, {
          stops,
          stopsText: stops.map(s => (typeof s === 'string' ? s : s.name)).slice(0, 12).join(' → ')
        });
      });
      this.setData({
        options: opts, modes: d.modes || [], modeLabel: d.modeLabel || '',
        loading: false, expandIdx: -1
      });
    }).catch(e => {
      this.setData({ loading: false });
      util.toast(util.errMsg(e));
    });
  },
  calcFare() {
    this.saveOD();
    api.get('/api/fare', { from: this.data.from, to: this.data.to }).then(d => {
      this.setData({ fare: d });
    }).catch(e => util.toast(util.errMsg(e)));
  },
  toggleOpt(e) {
    const idx = Number(e.currentTarget.dataset.idx);
    this.setData({ expandIdx: this.data.expandIdx === idx ? -1 : idx });
  },
  goLast() { this.saveOD(); wx.navigateTo({ url: '/pages/last/last' }); }
});
