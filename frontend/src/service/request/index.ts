import { createFlatRequest } from '@sa/axios';
import { useAuthStore } from '@/store/modules/auth';
import { getToken } from '@/store/modules/auth/shared';
import { getServiceBaseURL } from '@/utils/service';

interface WorkshopError {
  code?: string;
  message?: string;
  fields?: Record<string, string>;
  receiptId?: string;
  remainingQuantity?: string;
  locationCode?: string;
  batchId?: string;
  shortageQuantity?: string;
  unreturnedQuantity?: string;
  unit?: string;
}

const isDevProxy = import.meta.env.DEV && import.meta.env.VITE_HTTP_PROXY === 'Y';
const { baseURL } = getServiceBaseURL(import.meta.env, isDevProxy);

export const request = createFlatRequest<WorkshopError, unknown, Record<string, never>>(
  { baseURL },
  {
    onRequest(config) {
      const token = getToken();
      if (token && config.url !== '/auth/login') config.headers.set('Authorization', `Bearer ${token}`);
      return config;
    },
    isBackendSuccess: () => true,
    transform: response => response.data,
    onError(error) {
      if (error.response?.status !== 401 || error.config?.url === '/auth/login') return;
      const auth = useAuthStore();
      const sent = error.config?.headers.get('Authorization');
      if (auth.token && (!sent || sent === `Bearer ${auth.token}`)) void auth.resetStore();
    }
  }
);
