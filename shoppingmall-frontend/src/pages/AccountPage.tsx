import { useEffect, useState } from 'react';
import { Link, useLocation } from 'react-router';
import { getMyInfo } from '../api/memberApi';

export default function AccountPage() {
    const [member, setMember] = useState<Awaited<ReturnType<typeof getMyInfo>>>();
    const [failed, setFailed] = useState(false);
    const location = useLocation();
    useEffect(() => {
        let active = true;
        getMyInfo().then(data => { if (active) setMember(data); })
            .catch(() => { if (active) setFailed(true); });
        return () => { active = false; };
    }, []);

    return <main>
        <h1>내 정보</h1>
        {location.state?.passwordChanged && <p role="status">비밀번호가 변경되었습니다.</p>}
        {member ? <><p>ID: {member.loginId}</p><p>E-MAIL: {member.email}</p></>
            : <p>{failed ? '회원 정보를 불러오지 못했습니다.' : '회원 정보를 불러오는 중입니다.'}</p>}
        <Link to="/account/password">비밀번호 변경</Link>{' | '}
        <Link to="/orders">내 주문 내역</Link>
    </main>;
}
