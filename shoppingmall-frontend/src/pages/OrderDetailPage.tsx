import { useEffect, useRef, useState } from 'react';
import { Link, useParams } from 'react-router';
import axios from 'axios';

import { getMyOrder } from '../api/orderApi';
import { cancelCompletedPayment, getOrderPaymentId } from '../api/paymentApi';
import OrderProductsTable from '../components/OrderProductsTable';
import type { OrderResponse } from '../types/order';

import PaymentForm from '../components/PaymentForm';

function OrderDetail({ orderId, payment }: { orderId: number; payment: boolean }) {
    const [order, setOrder] = useState<OrderResponse | null>(null);
    const [isLoading, setIsLoading] = useState(true);
    const [errorMessage, setErrorMessage] = useState('');

    const cancelling = useRef(false);
    const [pending, setPending] = useState(false);
    const [cancelError, setCancelError] = useState('');
    const [cancelled, setCancelled] = useState(false);

    async function cancelPayment() {
        if (cancelling.current || !window.confirm('완료된 결제를 취소하시겠습니까?')) return;
        cancelling.current = true;
        setPending(true);
        setCancelError('');
        try {
            const payId = await getOrderPaymentId(orderId);
            await cancelCompletedPayment(payId);
            setOrder(current => current && { ...current, orderStatus: 'CANCELLED' });
            setCancelled(true);
        } catch (cause) {
            const latest = await getMyOrder(orderId).catch(() => null);
            if (latest) setOrder(latest);
            if (latest?.orderStatus === 'CANCELLED') {
                setCancelled(true);
            } else {
                setCancelError(axios.isAxiosError(cause) && cause.response?.data?.message
                    || '결제를 취소하지 못했습니다. 다시 시도해 주세요.');
            }
        } finally {
            cancelling.current = false;
            setPending(false);
        }
    }

    useEffect(() => {
        let isActive = true;
        const fetchOrder = async () => {
            try {
                const response = await getMyOrder(orderId);
                if (isActive) setOrder(response);
            } catch (error) {
                if (isActive) setErrorMessage(axios.isAxiosError<{ message: string }>(error)
                    ? error.response?.data.message ?? '주문 상세를 불러오지 못했습니다.'
                    : '알 수 없는 오류가 발생했습니다.');
            } finally {
                if (isActive) setIsLoading(false);
            }
        };
        void fetchOrder();
        return () => { isActive = false; };
    }, [orderId]);

    if (isLoading) return <p>주문 상세를 불러오는 중입니다.</p>;
    if (errorMessage) return <div><p role="alert">{errorMessage}</p><Link to="/orders">내 주문 내역</Link></div>;
    if (!order) return <p>주문 정보가 없습니다.</p>;

    if (payment && order.orderStatus === 'ORDERED') return <PaymentForm order={order} />;

    return (
        <div>
            <h1>주문 상세</h1>
            <p>주문 번호: {order.orderId}</p>
            <p>주문날짜: <time dateTime={order.orderDate}>{order.orderDate.replace('T', ' ').slice(0, 19)}</time></p>
            <p>주문 상태: {order.orderStatus}</p>
            <OrderProductsTable items={order.orderProducts} />
            <h2>총 가격: {order.totalOrderPrice.toLocaleString()}원</h2>
            {order.orderStatus === 'ORDERED' && <p><Link to={`/orders/${orderId}/payment`}>결제</Link></p>}
            {order.orderStatus === 'PAID' && <p>
                <button type="button" disabled={pending} onClick={() => void cancelPayment()}>
                    {pending ? '취소 처리 중…' : '결제 취소'}
                </button>
            </p>}
            {cancelled && <p role="status">결제가 취소되었습니다.</p>}
            {cancelError && <p role="alert">{cancelError}</p>}
            <Link to="/orders">내 주문 내역</Link>
        </div>
    );
}

function OrderDetailPage({ payment = false }: { payment?: boolean }) {
    const { orderId } = useParams<{ orderId: string }>();
    const parsedId = Number(orderId);
    if (!Number.isSafeInteger(parsedId) || parsedId < 1) return <p role="alert">주문 번호가 올바르지 않습니다.</p>;
    return <OrderDetail key={`${parsedId}-${payment}`} orderId={parsedId} payment={payment} />;
}

export default OrderDetailPage;
