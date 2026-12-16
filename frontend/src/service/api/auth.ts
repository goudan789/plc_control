import { request } from '../request';

export function fetchLogin(username: string, password: string) {
  return request<Api.Auth.WorkshopSession>({
    url: '/auth/login',
    method: 'post',
    data: { username, password }
  });
}
