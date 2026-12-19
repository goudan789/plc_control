import { computed, reactive, ref } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { defineStore } from 'pinia';
import { localStg, sessionStg } from '@/utils/storage';
import { fetchLogin } from '@/service/api';
import { useRouterPush } from '@/hooks/common/router';
import { SetupStoreId } from '@/enum';
import { useRouteStore } from '../route';
import { useTabStore } from '../tab';
import { clearAuthStorage, getAuthSession } from './shared';

export const useAuthStore = defineStore(SetupStoreId.Auth, () => {
  const route = useRoute();
  const router = useRouter();
  const routeStore = useRouteStore();
  const tabStore = useTabStore();
  const { toLogin, redirectFromLogin } = useRouterPush(false);
  const token = ref('');
  const loginLoading = ref(false);
  const loginError = ref('');
  const userInfo = reactive<Api.Auth.UserInfo>({ userId: '', userName: '', roles: [], buttons: [] });
  const isLogin = computed(() => Boolean(token.value));

  async function resetStore() {
    if (userInfo.userId) localStg.set('lastLoginUserId', userInfo.userId);
    clearAuthStorage();
    token.value = '';
    Object.assign(userInfo, { userId: '', userName: '', roles: [], buttons: [] });
    loginError.value = '';
    if (!route.meta.constant) await toLogin();
    tabStore.cacheTabs();
    routeStore.resetStore();
  }

  function initUserInfo() {
    const session = getAuthSession();
    if (!session) return;
    token.value = session.accessToken;
    Object.assign(userInfo, { userId: session.userId, userName: session.userName, roles: session.roles });
  }

  async function login(userName: string, password: string) {
    loginError.value = '';
    loginLoading.value = true;
    try {
      const { data, error } = await fetchLogin(userName, password);
      if (error) {
        loginError.value = error.response?.status === 401 ? '账号或密码错误，请重新输入。' : '无法登录，请检查服务后重试。';
        return false;
      }
      sessionStg.set('workshopSession', { ...data, userName });
      initUserInfo();
      const sameAccount = localStg.get('lastLoginUserId') === userInfo.userId;
      localStg.remove('lastLoginUserId');
      if (!sameAccount) {
        localStg.remove('globalTabs');
        tabStore.clearTabs();
      }
      await routeStore.initAuthRoute();
      const redirect = route.query.redirect;
      await redirectFromLogin(typeof redirect === 'string' && router.resolve(redirect).name !== 'not-found');
      return true;
    } finally {
      loginLoading.value = false;
    }
  }

  return { token, userInfo, isLogin, loginLoading, loginError, resetStore, login, initUserInfo };
});
