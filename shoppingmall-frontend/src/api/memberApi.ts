import axiosInstance, { acceptLogin } from './axiosInstance';
import type {
    MemberSignupRequest,
    MemberLoginRequest,
    AuthResponse,
} from '../types/member';


//회원가입 API
export const signup = async (request: MemberSignupRequest) => {
    const response = await axiosInstance.post('/members/signup', request);

    return response.data;
}

//로그인 API
export const login = async (request: MemberLoginRequest): Promise<AuthResponse> => {
    const response = await axiosInstance.post<AuthResponse>
    ('/members/login', request);

    acceptLogin(response.data);
    return response.data;
}



export { refreshAuth, logout } from './axiosInstance';

//내 정보 출력 API
export const getMyInfo = async () => {
    return (await axiosInstance.get<{ loginId: string; email: string }>('/members/me')).data;
};

export async function verifyPassword(currentPassword: string) {
    return (await axiosInstance.post<boolean>('/members/me/password/verify', { currentPassword })).data;
}

export async function changePassword(currentPassword: string, newPassword: string) {
    await axiosInstance.patch('/members/me/password', { currentPassword, newPassword });
}
