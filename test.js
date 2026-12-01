//동시 주문 테스트
const apiBase = 'http://localhost:8080/api';

//엑세스 토크 
const tokens = [
  '',
  '',
];
//동시 주문 테스트를 위한 배송 정보
const delivery = {
  name: '동시 주문 테스트',
  phoneNumber: '010-1234-5678',
  address1: '테스트 주소',
  address2: '',
  requestedTerm: '',
};

//동시 주문 테스트 실행
const results = await Promise.all(
  tokens.map(async (token, index) => {
    //동시 주문 테스트를 위한 API 호출
    const response = await fetch(`${apiBase}/orders`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify(delivery),
    });

    //결과 반환
    return {
      member: index === 0 ? 'A' : 'B',
      status: response.status,
      body: await response.json(),
    };
  }),
);

console.log(results);