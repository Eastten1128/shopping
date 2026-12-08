import { useState, type FormEvent } from 'react';
import { useNavigate } from 'react-router';
import { isAxiosError } from 'axios';
import { changePassword, verifyPassword } from '../api/memberApi';

export default function PasswordPage() {
    const navigate = useNavigate();
    const [current, setCurrent] = useState('');
    const [next, setNext] = useState('');
    const [repeat, setRepeat] = useState('');
    const [verified, setVerified] = useState<boolean | null>(null);
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState('');

    async function verify() {
        setBusy(true);
        setError('');
        setVerified(null);
        try {
            setVerified(current ? await verifyPassword(current) : false);
        } catch {
            setError('기존 비밀번호를 확인할 수 없습니다. 다시 시도해 주세요.');
        } finally {
            setBusy(false);
        }
    }

    async function submit(event: FormEvent) {
        event.preventDefault();
        if (!verified) return setError('기존 비밀번호를 확인해야 합니다');
        if (!/(?=.*[A-Za-z])(?=.*[0-9])(?=.*[\p{P}\p{S}]).{8,}/u.test(next)
            || new TextEncoder().encode(next).length > 72 || repeat !== next) {
            return setError('새 비밀번호가 올바르지 않습니다');
        }
        setBusy(true);
        setError('');
        try {
            await changePassword(current, next);
            navigate('/account', { replace: true, state: { passwordChanged: true } });
        } catch (cause) {
            if (isAxiosError(cause) && cause.response?.status === 409) {
                setVerified(false);
                setError('기존 비밀번호를 확인해야 합니다');
            } else {
                setError('비밀번호 변경 결과를 확인할 수 없습니다. 다시 확인해 주세요.');
            }
        } finally {
            setBusy(false);
        }
    }

    return <main>
        <h1>비밀번호 변경</h1>
        <form onSubmit={submit}><fieldset disabled={busy}>
            <label>기존 비밀번호: <input type="password" autoComplete="current-password" value={current}
                onChange={e => { setCurrent(e.target.value); setVerified(null); setError(''); }} /></label>
            <button type="button" onClick={verify}>비밀번호 확인</button>
            {verified !== null && <p role="status" style={{ color: verified ? 'green' : 'red' }}>
                {verified ? '기존 비밀번호와 일치합니다.' : '기존 비밀번호와 일치하지않습니다.'}</p>}
            <p><label>새 비밀번호: <input type="password" autoComplete="new-password" value={next}
                onChange={e => { setNext(e.target.value); setError(''); }} /></label></p>
            <p>영문, 숫자, 특수문자를 모두 포함해 8자 이상 입력해 주세요. 최대 72바이트까지 사용할 수 있습니다.</p>
            <label>새 비밀번호 재입력: <input type="password" autoComplete="new-password" value={repeat}
                onChange={e => { setRepeat(e.target.value); setError(''); }} /></label>
            {repeat && <p role="status" style={{ color: repeat === next ? 'green' : 'red' }}>
                {repeat === next ? '새 비밀번호와 일치합니다.' : '새 비밀번호와 일치하지 않습니다.'}</p>}
            <p><button type="submit">비밀번호 변경 확인</button>{' '}
                <button type="button" onClick={() => navigate('/account')}>취소</button></p>
            {error && <p role="alert" style={{ color: 'red' }}>{error}</p>}
        </fieldset></form>
    </main>;
}
