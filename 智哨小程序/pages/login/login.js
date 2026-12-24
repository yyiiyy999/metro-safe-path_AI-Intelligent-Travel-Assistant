const api = require('../../utils/api.js');
const util = require('../../utils/util.js');

Page({
  data: { phone: '', pwd: '', nickname: '' },
  onPhone(e) { this.setData({ phone: e.detail.value }); },
  onPwd(e) { this.setData({ pwd: e.detail.value }); },
  onNick(e) { this.setData({ nickname: e.detail.value }); },
  validate() {
    if (!/^\d{11}$/.test(this.data.phone)) { util.toast('请输入 11 位手机号'); return false; }
    if (!this.data.pwd) { util.toast('请输入密码'); return false; }
    return true;
  },
  doRegister() {
    if (!this.validate()) return;
    api.postQ('/api/account/register', {
      provider: 'phone', identifier: this.data.phone, password: this.data.pwd,
      nickname: this.data.nickname, deviceId: api.deviceId()
    }).then(() => {
      util.toast('注册成功，请登录', 'success');
    }).catch(e => util.toast(util.errMsg(e)));
  },
  doLogin() {
    if (!this.validate()) return;
    api.postQ('/api/account/login', {
      provider: 'phone', identifier: this.data.phone, password: this.data.pwd,
      deviceId: api.deviceId()
    }).then(d => {
      api.setToken(d.token || '');
      api.setUserInfo({ nickname: d.nickname, identifier: d.identifier });
      util.toast('登录成功', 'success');
      setTimeout(() => wx.navigateBack(), 800);
    }).catch(e => util.toast(util.errMsg(e)));
  }
});
