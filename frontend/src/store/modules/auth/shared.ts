import { sessionStg } from '@/utils/storage';

export function getAuthSession() {
  const session = sessionStg.get('workshopSession');
  return session && Date.parse(session.expiresAt) > Date.now() ? session : null;
}

export function getToken() {
  return getAuthSession()?.accessToken || '';
}

export function clearAuthStorage() {
  sessionStg.remove('workshopSession');
}
