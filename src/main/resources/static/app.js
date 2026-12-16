function formatClock(options) {
  return new Intl.DateTimeFormat('zh-CN', {
    timeZone: 'Asia/Shanghai', hour: '2-digit', minute: '2-digit', second: '2-digit',
    hourCycle: 'h23', ...options
  })
}

const fullClock = formatClock({ year: 'numeric', month: '2-digit', day: '2-digit' })
const shortClock = formatClock({ month: '2-digit', day: '2-digit' })
const clock = formatClock({})
const refreshInterval = 2000
const pageSize = 20

class ApiFailure extends Error {
  constructor(status, message, payload) {
    super(message)
    this.status = status
    this.code = payload?.code
    this.fields = payload?.fields || {}
  }
}

Vue.createApp({
  data() {
    return {
      user: JSON.parse(sessionStorage.getItem('user')), username: '', password: '', showPassword: false,
      saving: false, formError: '', fieldErrors: {}, keyword: '', state: '', page: 1, pageSize,
      items: [], total: 0, listUpdated: null, listError: '', listPending: false, loadedQuery: null,
      listRequest: null, listDelay: null, detailRequest: null, detailUpdated: null, detailError: '',
      selected: null, detailTrigger: null, listScroll: 0,
      mode: '', draft: {}, newHost: null, credential: '', copied: false, copyMessage: '',
      confirmClose: false, now: Date.now()
    }
  },
  computed: {
    role() {
      return { ADMIN: '管理员', DUTY: '值班员', REPAIR: '维修员' }[this.user.roles[0]]
    },
    isAdmin() { return this.user.roles.includes('ADMIN') },
    query() {
      return new URLSearchParams({ keyword: this.keyword, state: this.state, page: this.page, size: this.pageSize }).toString()
    },
    listIsCurrent() { return this.loadedQuery === this.query && this.listUpdated !== null },
    heartbeatAge() {
      if (!this.selected?.lastHeartbeatAt) return ''
      const seconds = Math.max(0, Math.floor((this.now - Date.parse(this.selected.lastHeartbeatAt)) / 1000))
      if (seconds < 60) return seconds + ' 秒前'
      if (seconds < 3600) return Math.floor(seconds / 60) + ' 分钟前'
      if (seconds < 86400) return Math.floor(seconds / 3600) + ' 小时前'
      return Math.floor(seconds / 86400) + ' 天前'
    }
  },
  watch: {
    query() {
      if (!this.user) return
      this.listRequest?.abort()
      this.listRequest = null
      this.listError = ''
      this.listPending = true
      clearTimeout(this.listDelay)
      this.listDelay = setTimeout(() => {
        this.listDelay = null
        this.refreshList()
      }, 200)
    }
  },
  mounted() {
    window.addEventListener('keydown', this.closeDetailFromKeyboard)
    this.refreshList()
    this.timer = setInterval(() => {
      this.now = Date.now()
      this.refreshList()
      this.refreshDetail()
    }, refreshInterval)
  },
  beforeUnmount() {
    window.removeEventListener('keydown', this.closeDetailFromKeyboard)
    clearInterval(this.timer)
    this.cancelQueries()
  },
  methods: {
    time(value) { return fullClock.format(new Date(value)) },
    shortTime(value) { return shortClock.format(new Date(value)) },
    timeOfDay(value) { return clock.format(new Date(value)) },
    status(state) { return { ONLINE: '在线', PENDING: '待接入' }[state] || state },
    async api(path, { body, signal } = {}) {
      const headers = {}
      const token = this.user?.accessToken
      if (token) headers.Authorization = 'Bearer ' + token
      if (body) headers['Content-Type'] = 'application/json'
      let response
      try {
        response = await fetch('/api/v1' + path, {
          headers, method: body ? 'POST' : 'GET', body: JSON.stringify(body), cache: 'no-store', signal
        })
      } catch (error) {
        if (error.name === 'AbortError') throw error
        throw new ApiFailure(0, '无法连接到平台，请稍后重试。')
      }
      const payload = await response.json().catch(() => null)
      if (response.status === 401 && token && this.user?.accessToken === token) {
        this.logout('登录已过期，请重新登录。')
      }
      if (!response.ok || !payload) {
        throw new ApiFailure(response.status, payload?.message || '平台暂时无法处理请求，请稍后重试。', payload)
      }
      return payload
    },
    async login() {
      if (this.saving) return
      this.saving = true
      this.formError = ''
      try {
        const data = await this.api('/auth/login', { body: { username: this.username, password: this.password } })
        this.user = { ...data, name: this.username }
        sessionStorage.setItem('user', JSON.stringify(this.user))
        this.refreshList()
        this.$nextTick(() => this.$refs.overview?.focus())
      } catch (error) {
        this.formError = error.status === 401 ? '账号或密码错误，请重新输入。' : error.message
        this.$nextTick(() => this.$refs.password?.focus())
      } finally {
        this.password = ''
        this.showPassword = false
        this.saving = false
      }
    },
    cancelQueries() {
      clearTimeout(this.listDelay)
      this.listDelay = null
      this.listRequest?.abort()
      this.listRequest = null
      this.detailRequest?.abort()
      this.detailRequest = null
    },
    logout(message = '') {
      sessionStorage.removeItem('user')
      this.cancelQueries()
      this.user = this.selected = this.listUpdated = this.detailUpdated = this.loadedQuery = null
      this.listError = this.detailError = this.keyword = this.state = ''
      this.formError = message
      this.items = []
      this.page = 1
      this.total = 0
      this.listPending = false
      this.clearDialog()
      this.$nextTick(() => this.$refs.username?.focus())
    },
    clearFilters() {
      this.keyword = this.state = ''
      this.page = 1
    },
    async refreshList() {
      if (!this.user || this.listDelay || this.listRequest) return
      const request = new AbortController()
      const query = this.query
      this.listRequest = request
      this.listPending = true
      try {
        const data = await this.api('/hosts?' + query, { signal: request.signal })
        if (this.listRequest !== request || this.query !== query) return
        this.items = data.items
        this.total = data.total
        this.loadedQuery = query
        this.listUpdated = Date.now()
        this.listError = ''
      } catch (error) {
        if (this.listRequest === request) this.listError = error.message
      } finally {
        if (this.listRequest === request) {
          this.listRequest = null
          this.listPending = false
        }
      }
    },
    async refreshDetail() {
      if (!this.user || !this.selected || this.detailRequest) return
      const request = new AbortController()
      this.detailRequest = request
      try {
        const data = await this.api('/hosts/' + this.selected.hostId, { signal: request.signal })
        if (this.detailRequest !== request) return
        this.selected = data.host
        this.now = this.detailUpdated = Date.now()
        this.detailError = ''
      } catch (error) {
        if (this.detailRequest === request) this.detailError = '设备详情刷新失败，请重试。'
      } finally {
        if (this.detailRequest === request) this.detailRequest = null
      }
    },
    showHost(host, trigger = null) {
      if (!this.selected) this.listScroll = window.scrollY
      this.detailRequest?.abort()
      this.detailRequest = null
      this.detailTrigger = trigger
      this.selected = host
      this.detailError = ''
      this.detailUpdated = trigger ? this.listUpdated : null
      this.refreshDetail()
      this.$nextTick(() => this.$refs.detailHeading?.focus())
    },
    closeDetail() {
      const trigger = this.detailTrigger
      this.detailRequest?.abort()
      this.detailRequest = this.selected = this.detailTrigger = null
      this.$nextTick(() => {
        const focusTarget = trigger?.isConnected ? trigger : this.$refs.overview
        focusTarget?.focus({ preventScroll: true })
        if (window.matchMedia('(max-width: 860px)').matches) window.scrollTo(0, this.listScroll)
      })
    },
    closeDetailFromKeyboard(event) {
      if (event.key === 'Escape' && !event.defaultPrevented && !this.$refs.modal?.open && this.selected) {
        event.preventDefault()
        this.closeDetail()
      }
    },
    openForm() {
      this.mode = 'register'
      this.draft = { code: '', name: '', lineName: '' }
      this.formError = ''
      this.fieldErrors = {}
      this.$nextTick(() => this.$refs.modal?.showModal())
    },
    async register() {
      if (this.saving) return
      this.saving = true
      this.formError = ''
      this.fieldErrors = {}
      try {
        const data = await this.api('/hosts', { body: this.draft })
        this.credential = data.ingestToken
        this.newHost = { ...this.draft, hostId: data.hostId, code: data.code, state: 'PENDING' }
        this.mode = 'credential'
        this.$nextTick(() => this.$refs.credentialHeading?.focus())
        this.refreshList()
      } catch (error) {
        this.fieldErrors = error.code === 'CODE_EXISTS' ? { code: error.message } : error.fields || {}
        if (Object.keys(this.fieldErrors).length === 0 && this.user) this.formError = error.message
      } finally {
        this.saving = false
      }
    },
    requestDialogClose() {
      if (this.saving) return
      if (this.mode === 'credential') {
        if (this.copied) this.finishRegistration()
        else this.confirmClose = true
        return
      }
      this.clearDialog()
    },
    finishRegistration() {
      const host = this.newHost
      this.clearDialog()
      this.showHost(host)
    },
    clearDialog() {
      this.$refs.modal?.close()
      this.mode = this.credential = this.copyMessage = ''
      this.newHost = null
      this.copied = this.confirmClose = false
    },
    async copyToken() {
      try {
        await navigator.clipboard.writeText(this.credential)
        this.copied = true
        this.confirmClose = false
        this.copyMessage = '上报凭据已复制。'
      } catch {
        const input = this.$refs.token
        input?.focus()
        input?.select()
        this.copyMessage = '请手动复制已选中的凭据。'
      }
    }
  }
}).mount('#app')
