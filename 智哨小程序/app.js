const api = require('./utils/api.js');

App({
  globalData: {
    version: 'MP-1.0.0',
    from: '春熙路',
    to: '犀浦',
    time: '22:30',
    stations: []
  },
  onLaunch() {
    // 预取站名列表，减少各页等待
    api.stationNames().then(list => {
      this.globalData.stations = list;
    }).catch(() => {});
  }
});
