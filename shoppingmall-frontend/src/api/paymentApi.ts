import axiosInstance from './axiosInstance';

export async function payOrder(orderId: number, cardCompany: string, cardNumber: string) {
    const { data } = await axiosInstance.post<{ payId: number }>(`/orders/${orderId}/payments`, {
        cardCompany,
        cardNumber: `****-****-****-${cardNumber.slice(-4)}`,
    });
    return data.payId;
}

export async function confirmPayment(payId: number) {
    await axiosInstance.post(`/payments/${payId}/confirm`);
}

export async function getOrderPaymentId(orderId: number): Promise<number> {
    const { data } = await axiosInstance.get<{ payId: number }>(`/orders/${orderId}/payment`);
    return data.payId;
}

export async function cancelCompletedPayment(payId: number): Promise<void> {
    await axiosInstance.patch(`/payments/${payId}/cancel`);
}
