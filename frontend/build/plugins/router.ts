import type { RouteMeta } from 'vue-router';
import type { RouteKey } from '@elegant-router/types';
import ElegantVueRouter from '@elegant-router/vue/vite';
import { purchaseReviewer, purchaseRoles, warehouseCountReviewer, warehouseKeeper, workshopRoles } from '../../src/constants/access';

export function setupElegantRouter() {
  return ElegantVueRouter({
    layouts: {
      base: 'src/layouts/base-layout/index.vue',
      blank: 'src/layouts/blank-layout/index.vue'
    },
    routePathTransformer(routeName, routePath) {
      const key = routeName as RouteKey;

      if (key === 'login') {
        const modules: UnionKey.LoginModule[] = ['pwd-login', 'code-login', 'register', 'reset-pwd', 'bind-wechat'];

        const moduleReg = modules.join('|');

        return `/login/:module(${moduleReg})?`;
      }

      return routePath;
    },
    onRouteMetaGen(routeName) {
      const key = routeName as RouteKey;

      const constantRoutes: RouteKey[] = ['login', '403', '404', '500'];

      const meta: Partial<RouteMeta> = {
        title: key,
        i18nKey: `route.${key}` as App.I18n.I18nKey
      };

      if (constantRoutes.includes(key)) {
        meta.constant = true;
      }

      if (routeName === 'home') {
        meta.roles = [...workshopRoles];
        meta.icon = 'mdi:monitor-dashboard';
        meta.order = 1;
      }
      if (routeName === 'work-orders') {
        meta.roles = [...workshopRoles];
        meta.icon = 'mdi:clipboard-list-outline';
        meta.tabPathOnly = true;
        meta.order = 2;
      }
      if (routeName === 'suppliers') {
        meta.roles = [...purchaseRoles];
        meta.icon = 'mdi:domain';
        meta.order = 3;
      }
      if (routeName === 'purchase-plans') {
        meta.roles = [...purchaseRoles];
        meta.icon = 'mdi:clipboard-text-outline';
        meta.order = 4;
      }
      if (routeName === 'purchase-reviews') {
        meta.roles = [purchaseReviewer];
        meta.icon = 'mdi:clipboard-check-outline';
        meta.order = 5;
      }
      if (routeName === 'purchase-contracts') {
        meta.roles = [...purchaseRoles];
        meta.icon = 'mdi:file-document-outline';
        meta.order = 6;
      }
      if (routeName === 'purchase-receipts') {
        meta.roles = [...purchaseRoles];
        meta.icon = 'mdi:truck-delivery-outline';
        meta.order = 7;
      }
      if (routeName === 'warehouse-inbounds') {
        meta.roles = [warehouseKeeper];
        meta.icon = 'mdi:package-down';
        meta.order = 8;
      }
      if (routeName === 'warehouse-stocks') {
        meta.roles = [warehouseKeeper];
        meta.icon = 'mdi:layers-triple-outline';
        meta.order = 9;
      }
      if (routeName === 'warehouse-locations') {
        meta.roles = [warehouseKeeper];
        meta.icon = 'mdi:map-marker-outline';
        meta.order = 10;
      }
      if (routeName === 'warehouse-counts') {
        meta.roles = [warehouseKeeper, warehouseCountReviewer];
        meta.icon = 'mdi:clipboard-list-outline';
        meta.order = 11;
      }
      return meta;
    }
  });
}
