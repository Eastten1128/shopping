import { useRef, useState, type SubmitEvent } from 'react';
import { Link, useNavigate } from 'react-router';
import axios from 'axios';
import { confirmPayment, payOrder } from '../api/paymentApi';
import { cancelOrder, getMyOrder } from '../api/orderApi';
import type { OrderResponse } from '../types/order';

export default function PaymentForm({ order }: { order: OrderResponse }) {
    const navigate = useNavigate();
    const detailPath = `/orders/${order.orderId}`;
    const storageKey = `pending-payment:${order.memberId}:${order.orderId}`;
    const [payId, setPayId] = useState(() => Number(sessionStorage.getItem(storageKey)) || null);
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState('');
    const submitting = useRef(false);

    async function submit(event: SubmitEvent<HTMLFormElement>) {
        event.preventDefault();
        if (submitting.current) return;
        const form = event.currentTarget;
        submitting.current = true;
        setBusy(true);
        setError('');
        let id = payId;
        try {
            if (!id) {
                const fields = new FormData(form);
                id = await payOrder(order.orderId, String(fields.get('cardCompany')).trim(), String(fields.get('cardNumber')));
                setPayId(id);
                form.reset();
                sessionStorage.setItem(storageKey, String(id));
            }
            await confirmPayment(id);
            sessionStorage.removeItem(storageKey);
            navigate(detailPath, { replace: true });
        } catch (cause) {
            if (id) {
                // 응답 유실과 실제 결제 실패를 서버의 주문 상태로 구분한다.
                const latest = await getMyOrder(order.orderId).catch(() => null);
                if (latest && latest.orderStatus !== 'ORDERED') {
                    sessionStorage.removeItem(storageKey);
                    navigate(detailPath, { replace: true });
                    return;
                }
            }
            setError(axios.isAxiosError(cause) && cause.response?.data?.message
                || '결제 요청을 완료하지 못했습니다. 다시 확인해 주세요.');
        } finally {
            submitting.current = false;
            setBusy(false);
        }
    }

    async function cancel() {
        if (submitting.current) return;
        submitting.current = true;
        setBusy(true);
        setError('');
        try {
            try {
                await cancelOrder(order.orderId);
            } catch (cause) {
                const latest = await getMyOrder(order.orderId).catch(() => null);
                if (latest?.orderStatus !== 'CANCELLED') throw cause;
            }
            sessionStorage.removeItem(storageKey);
            navigate(detailPath, { replace: true });
        } catch (cause) {
            setError(axios.isAxiosError(cause) && cause.response?.data?.message
                || '결제를 취소하지 못했습니다. 다시 시도해 주세요.');
        } finally {
            submitting.current = false;
            setBusy(false);
        }
    }

    return <main>
        <h1>결제</h1>
        <p>주문 번호 {order.orderId}</p>
        <form onSubmit={submit}>
            {!payId && <fieldset disabled={busy}>
                <legend>모의 결제 카드 정보</legend>
                <p><label>카드사 <input name="cardCompany" required maxLength={255} pattern=".*\S.*" /></label></p>
                <p><label>카드번호 16자리 <input type="password" name="cardNumber" inputMode="numeric"
                    autoComplete="off" pattern="[0-9]{16}" maxLength={16} required /></label></p>
            </fieldset>}
            <p><label>결제 금액 <input readOnly value={order.totalOrderPrice.toLocaleString() + '원'} /></label></p>
            {error && <p role="alert">{error}</p>}
            <button type="submit" disabled={busy}>{busy ? '결제 처리 중…' : '결제확인'}</button>{' '}
            <button type="button" disabled={busy} onClick={cancel}>결제취소</button>
        </form>
        <Link to={detailPath}>주문 상세</Link>
    </main>;
}
