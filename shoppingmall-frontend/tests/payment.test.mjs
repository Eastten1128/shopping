import assert from 'node:assert/strict';
import { test } from 'node:test';
import { pathToFileURL, fileURLToPath } from 'node:url';
import { createServer } from 'vite';
import react from '@vitejs/plugin-react';

const { chromium } = await import(process.env.PLAYWRIGHT_MODULE_PATH
    ? pathToFileURL(process.env.PLAYWRIGHT_MODULE_PATH).href : 'playwright');

test('배송 정보 제출, 카드 검증, 확정 응답 오류 후 같은 결제로 재시도', async () => {
    const server = await createServer({
        root: fileURLToPath(new URL('..', import.meta.url)),
        configFile: false, plugins: [react()], server: { host: '127.0.0.1', port: 0 },
    });
    let browser;
    try {
        await server.listen();
        browser = await chromium.launch({ channel: 'msedge', headless: true });
        const page = await browser.newPage();
        const order = { orderId: 7, memberId: 1, orderDate: '2026-01-01T12:00:00',
            orderStatus: 'ORDERED', totalOrderPrice: 8000, orderProducts: [] };
        const payments = [];
        let confirmations = 0;
        let cancellations = 0;
        await page.route(url => url.pathname.startsWith('/api/'), async route => {
            const path = new URL(route.request().url()).pathname;
            const send = (json, status = 200) => route.fulfill({ json, status });
            switch (path) {
                case '/api/members/refresh':
                    return send({ accessToken: 'test', memberId: 1, loginId: 'buyer', role: 'USER' });
                case '/api/carts/me':
                    return send({ items: [{ cartItemId: 1, productName: '상품', quantity: 1, totalPrice: 7000 }], totalCartPrice: 7000 });
                case '/api/orders':
                case '/api/orders/7':
                    return send(order);
                case '/api/orders/7/cancel':
                    assert.equal(route.request().method(), 'PATCH');
                    if (++cancellations === 1) return send({ message: '취소 요청을 처리하지 못했습니다.' }, 500);
                    order.orderStatus = 'CANCELLED';
                    return send({ message: '예약 반환에 실패했습니다.' }, 500);
                case '/api/orders/7/payments':
                    payments.push(route.request().postDataJSON());
                    return send({ payId: 8 }, 201);
                case '/api/payments/8/confirm':
                    if (++confirmations === 1) return send({ message: '확정 결과를 확인해 주세요.' }, 503);
                    order.orderStatus = 'PAID';
                    return route.fulfill({ status: 201, body: '' });
                default:
                    return send({}, 404);
            }
        });
        await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/orders/new`);
        await page.getByLabel('이름').fill('구매자');
        await page.getByLabel('주소1').fill('서울');
        for (const [label, value] of [['앞 3자리', '010'], ['중간 4자리', '1234'], ['끝 4자리', '5678']]) {
            await page.getByLabel('전화번호 ' + label).fill(value);
        }
        await page.getByRole('button', { name: '결제', exact: true }).click();
        const amount = page.getByLabel('결제 금액');
        assert.equal(await amount.inputValue(), '8,000원');
        assert.equal(await amount.isEditable(), false);
        assert.equal(await page.getByRole('button', { name: '결제취소' }).isEnabled(), true);
        await page.getByLabel('카드사').fill('테스트카드');
        const card = page.getByLabel('카드번호 16자리');
        await card.fill('1234');
        const confirm = page.getByRole('button', { name: '결제확인' });
        await confirm.click();
        assert.equal(await card.evaluate(input => input.validity.patternMismatch), true);
        assert.equal(payments.length, 0);
        await card.fill('0000000000001234');
        await confirm.click();
        await page.getByRole('alert').waitFor();
        await page.reload();
        await confirm.click();
        await page.getByText('주문 상태: PAID').waitFor();
        assert.deepEqual(payments, [{ cardCompany: '테스트카드', cardNumber: '****-****-****-1234' }]);
        assert.equal(confirmations, 2);

        order.orderStatus = 'ORDERED';
        await page.goto(new URL('/orders/7/payment', page.url()).href);
        const cancel = page.getByRole('button', { name: '결제취소' });
        await cancel.click();
        await page.getByRole('alert').getByText('취소 요청을 처리하지 못했습니다.').waitFor();
        assert.equal(new URL(page.url()).pathname, '/orders/7/payment');
        await cancel.click();
        await page.getByText('주문 상태: CANCELLED').waitFor();
        assert.equal(cancellations, 2);
        assert.equal(payments.length, 1);
    } finally {
        await browser?.close();
        await server.close();
    }
});

test('주문 상세에서 완료 결제 취소 및 응답 오류 후 상태 확인', async () => {
    const server = await createServer({
        root: fileURLToPath(new URL('..', import.meta.url)),
        configFile: false, plugins: [react()], server: { host: '127.0.0.1', port: 0 },
    });
    let browser;
    try {
        await server.listen();
        browser = await chromium.launch({ channel: 'msedge', headless: true });
        for (const responseLost of [false, true]) {
            const page = await browser.newPage();
            const order = { orderId: 7, memberId: 1, orderDate: '2026-01-01T12:00:00',
                orderStatus: 'PAID', totalOrderPrice: 8000, orderProducts: [] };
            let patches = 0;
            let lookups = 0;
            let orderReads = 0;
            const responseGate = Promise.withResolvers();
            try {
                await page.route(url => url.pathname.startsWith('/api/'), async route => {
                    const path = new URL(route.request().url()).pathname;
                    const send = (json, status = 200) => route.fulfill({ json, status });
                    switch (path) {
                        case '/api/members/refresh':
                            return send({ accessToken: 'test', memberId: 1, loginId: 'buyer', role: 'USER' });
                        case '/api/orders/7':
                            orderReads++;
                            return send(order);
                        case '/api/orders/7/payment':
                            lookups++;
                            return send({ payId: 8 });
                        case '/api/payments/8/cancel':
                            assert.equal(route.request().method(), 'PATCH');
                            patches++;
                            await responseGate.promise;
                            order.orderStatus = 'CANCELLED';
                            return responseLost
                                ? send({ message: 'Redis 반환 실패' }, 500)
                                : send({ orderStatus: order.orderStatus, payStatus: 'CANCELLED' });
                        default:
                            return send({}, 404);
                    }
                });
                await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/orders/7`);
                page.once('dialog', dialog => dialog.dismiss());
                await page.getByRole('button', { name: '결제 취소', exact: true }).click();
                assert.equal(lookups, 0);
                const initialOrderReads = orderReads;

                page.once('dialog', dialog => dialog.accept());
                const request = page.waitForRequest('**/api/payments/8/cancel');
                await page.getByRole('button', { name: '결제 취소', exact: true }).click();
                await request;
                const pending = page.getByRole('button', { name: '취소 처리 중…' });
                assert.equal(await pending.isDisabled(), true);
                await pending.evaluate(button => button.click());
                responseGate.resolve();
                await page.getByRole('status').getByText('결제가 취소되었습니다.').waitFor();
                await page.getByText('주문 상태: CANCELLED').waitFor();
                assert.equal(await page.getByRole('button', { name: '결제 취소', exact: true }).count(), 0);
                assert.equal(lookups, 1);
                assert.equal(patches, 1);
                assert.equal(orderReads - initialOrderReads, responseLost ? 1 : 0);
                await page.reload();
                await page.getByText('주문 상태: CANCELLED').waitFor();
                assert.equal(await page.getByRole('button', { name: '결제 취소', exact: true }).count(), 0);
            } finally {
                responseGate.resolve();
                await page.close();
            }
        }
    } finally {
        await browser?.close();
        await server.close();
    }
});
