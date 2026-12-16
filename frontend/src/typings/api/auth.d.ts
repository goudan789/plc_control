declare namespace Api {
  namespace Auth {
    interface WorkshopSession {
      accessToken: string;
      expiresAt: string;
      userId: string;
      roles: string[];
    }

    interface UserInfo {
      userId: string;
      userName: string;
      roles: string[];
      buttons: string[];
    }
  }
}
