const api = require('../../utils/api.js');
Page({
  data: { weather: {}, svc: {}, quality: null, model: null, announcements: [] },
  onLoad() {
    api.get('/api/weather').then(d => this.setData({ weather: d })).catch(() => {});
    api.get('/api/service/status').then(d => this.setData({ svc: d })).catch(() => {});
    api.get('/api/data/quality').then(d => this.setData({ quality: d })).catch(() => {});
    api.get('/api/predict/model-status').then(d => this.setData({ model: d.model || d })).catch(() => {});
    api.get('/api/announcements').then(d => this.setData({ announcements: d || [] })).catch(() => {});
  }
});
