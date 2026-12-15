const formatTime = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23'
})

Vue.createApp({
  data() {
    return {
      user: JSON.parse(sessionStorage.getItem('user')), username: '', password: '',
      saving: false, formError: '', error: '', keyword: '', state: '', page: 1,
      items: [], total: 0, updated: null, selected: null, credential: '', draft: {},
      mode: '', copyText: '', requestNumber: 0
    }
  },
  computed: {
    role() {
      return { ADMIN: '管理员', DUTY: '值班员', REPAIR: '维修员' }[this.user.roles[0]]
    }
  },
  watch: {
    keyword: 'filterChanged',
    state: 'filterChanged',
    page: 'refresh'
  },
  mounted() {
    this.refresh()
    this.timer = setInterval(() => this.refresh(), 2000)
  },
  beforeUnmount() {
    clearInterval(this.timer)
  },
  methods: {
    time(value) { return value ? formatTime.format(new Date(value)) : '—' },
    status(host) { return host.state === 'ONLINE' ? '在线' : '待接入' },
    async api(path, body) {
      const headers = {}
      const token = this.user?.accessToken
      if (token) headers.Authorization = 'Bearer ' + token
      if (body) headers['Content-Type'] = 'application/json'
      const response = await fetch('/api/v1' + path, {
        headers, method: body ? 'POST' : 'GET', body: JSON.stringify(body), cache: 'no-store'
      })
      if (response.status === 401 && token && this.user?.accessToken === token) {
        this.logout()
        this.formError = '登录已过期，请重新登录'
      }
      const data = await response.json()
      if (!response.ok) throw new Error(data.message || '请求失败，请重试')
      return data
    },
    async login() {
      this.saving = true
      this.formError = ''
      try {
        const data = await this.api('/auth/login', { username: this.username, password: this.password })
        this.user = { ...data, name: this.username }
        sessionStorage.setItem('user', JSON.stringify(this.user))
        this.refresh()
      } catch (e) {
        this.formError = e.message
      } finally {
        this.password = ''
        this.saving = false
      }
    },
    logout() {
      sessionStorage.removeItem('user')
      this.requestNumber++
      this.user = this.selected = this.updated = null
      this.credential = this.error = this.formError = this.keyword = this.state = ''
      this.items = []
      this.page = 1
      this.total = 0
    },
    filterChanged() {
      if (this.page === 1) this.refresh()
      else this.page = 1
    },
    async refresh() {
      if (!this.user) return
      const number = ++this.requestNumber
      const id = this.selected?.hostId
      const query = new URLSearchParams({ keyword: this.keyword, state: this.state, page: this.page })
      try {
        const [page, detail] = await Promise.all([
          this.api('/hosts?' + query), id && this.api('/hosts/' + id)
        ])
        if (number !== this.requestNumber) return
        this.items = page.items
        this.total = page.total
        if (detail && this.selected?.hostId === id) this.selected = detail.host
        this.updated = Date.now()
        this.error = ''
      } catch (e) {
        if (number === this.requestNumber) this.error = '刷新失败，正在重试。' + e.message
      }
    },
    openForm() {
      this.mode = 'register'
      this.draft = { code: '', name: '', lineName: '' }
      this.formError = ''
      this.$refs.modal.showModal()
    },
    async register() {
      this.saving = true
      this.formError = ''
      try {
        const data = await this.api('/hosts', this.draft)
        this.credential = data.ingestToken
        this.copyText = '复制凭据'
        this.keyword = this.state = ''
        this.page = 1
        this.showHost({ ...this.draft, hostId: data.hostId, code: data.code, state: 'PENDING' })
      } catch (e) {
        this.formError = e.message
      } finally {
        this.saving = false
      }
    },
    showHost(host) {
      this.selected = host
      this.mode = 'detail'
      if (!this.$refs.modal.open) this.$refs.modal.showModal()
      this.refresh()
    },
    dismiss() {
      if (this.saving) return
      this.$refs.modal.close()
      this.selected = null
      this.credential = this.mode = ''
    },
    async copyToken() {
      try {
        await navigator.clipboard.writeText(this.credential)
        this.copyText = '已复制'
      } catch {
        this.copyText = '请选中凭据手动复制'
      }
    }
  }
}).mount('#app')
