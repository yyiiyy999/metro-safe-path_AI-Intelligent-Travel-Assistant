const api = require('../../utils/api.js');
const util = require('../../utils/util.js');

Page({
  data: {
    stations: [], station: '', stIdx: 0, info: null,
    lineText: '', exitText: '', facilityText: '', linkText: ''
  },
  onLoad(options) {
    const name = options.name ? decodeURIComponent(options.name) : '';
    api.stationNames().then(list => {
      const st = list.indexOf(name) >= 0 ? name : (list[0] || '');
      this.setData({ stations: list, station: st }, () => {
        this.setData({ stIdx: Math.max(0, list.indexOf(st)) });
        this.load();
      });
    }).catch(() => {});
  },
  onStation(e) { this.setData({ station: this.data.stations[e.detail.value] }); },
  load() {
    if (!this.data.station) return;
    api.get('/api/station/info', { name: this.data.station, date: util.today() }).then(d => {
      this.setData({
        info: d,
        lineText: (d.lines || []).map(l => l.lineNum).join('、'),
        exitText: (d.exits || []).map(x => x.name + ' ' + (x.text || '')).join('；'),
        facilityText: (d.facilities || []).join('、'),
        linkText: (d.nightLinks || []).map(x => x.text).join('；')
      });
    }).catch(e => util.toast(util.errMsg(e)));
  }
});
