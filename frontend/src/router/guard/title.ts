import type { RouteMeta, Router } from 'vue-router';
import { useTitle } from '@vueuse/core';
import { $t } from '@/locales';

export function createDocumentTitleGuard(router: Router) {
  router.afterEach(to => {
    updateDocumentTitle(to.meta);
  });
}

export function updateDocumentTitle({ i18nKey, title }: RouteMeta) {
  const pageTitle = i18nKey ? $t(i18nKey) : title;
  const platformTitle = $t('system.title');
  useTitle(pageTitle ? `${pageTitle} - ${platformTitle}` : platformTitle);
}
