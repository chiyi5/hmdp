import http from 'k6/http';
import { check } from 'k6';

// 重复点击：同一个用户连续点 10 次，必须复用同一个 requestId，只产生一个订单。
// 用法：
//   $env:TOKEN="xxx"; $env:VOUCHER_ID="1"; k6 run loadtest/repeat-click.js

const BASE = __ENV.BASE_URL || 'http://127.0.0.1:8080';
const VOUCHER = __ENV.VOUCHER_ID;
const TOKEN = __ENV.TOKEN;

export const options = {
  scenarios: {
    repeat: {
      executor: 'per-vu-iterations',
      vus: 1,
      iterations: 10,
    },
  },
};

let firstRequestId = null;

export default function () {
  if (!VOUCHER || !TOKEN) throw new Error('缺少 VOUCHER_ID 或 TOKEN');
  const res = http.post(`${BASE}/api/voucher-order/seckill/${VOUCHER}`, null, {
    headers: { Authorization: `Bearer ${TOKEN}` },
    tags: { name: 'repeat-click' },
  });

  check(res, {
    'accepted': (r) => r.status === 202,
  });

  if (res.status === 202) {
    const requestId = res.json().data.requestId;
    if (firstRequestId === null) {
      firstRequestId = requestId;
    } else {
      check(requestId, {
        'same requestId for duplicate clicks': (value) => value === firstRequestId,
      });
    }
  }
}
