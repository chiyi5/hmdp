import http from 'k6/http';
import { check, sleep } from 'k6';

// 接单压测：VUS 默认 2000，库存建议 100。
// 用法：
//   $env:TOKENS="token1,token2,..."; $env:VOUCHER_ID="1"
//   k6 run loadtest/seckill.js
// 注意：应用默认每 IP 每秒 2 令牌，压测前把 SECKILL_RATE_LIMIT / SECKILL_RATE_CAPACITY 调高，
//       或者用多台机器/多出口 IP，否则大部分请求会被 429 拦截。

const BASE = __ENV.BASE_URL || 'http://127.0.0.1:8080';
const VOUCHER = __ENV.VOUCHER_ID;
// Windows 环境变量有长度限制，优先从文件读 token（逗号分隔）
const TOKENS = __ENV.TOKENS_FILE
  ? open(__ENV.TOKENS_FILE).split(',').map((t) => t.trim()).filter(Boolean)
  : (__ENV.TOKENS || __ENV.TOKEN || '').split(',').filter(Boolean);

export const options = {
  scenarios: {
    seckill: {
      executor: 'constant-vus',
      vus: Number(__ENV.VUS || 2000),
      duration: __ENV.DURATION || '30s',
    },
  },
  thresholds: {
    // G2 只把“不超卖、订单与库存一致”当门禁（由 verify-seckill 核对）。
    // P99 如实输出，不设通过线；性能目标留给 M7-07。
    http_req_failed: ['rate<0.01'],
  },
};

export default function () {
  if (!VOUCHER) throw new Error('缺少 VOUCHER_ID');
  if (TOKENS.length === 0) throw new Error('缺少 TOKENS/TOKEN');
  const token = TOKENS[(__VU - 1) % TOKENS.length];

  const res = http.post(`${BASE}/api/voucher-order/seckill/${VOUCHER}`, null, {
    headers: { Authorization: `Bearer ${token}` },
    tags: { name: 'seckill' },
  });

  check(res, {
    'accepted or business rejection': (r) => r.status === 202 || r.status === 200,
    'not server error': (r) => r.status < 500,
  });

  if (res.status === 202) {
    const body = res.json();
    const requestId = body.data && body.data.requestId;
    let status = body.data && body.data.status;
    for (let i = 0; i < 20 && requestId; i++) {
      if (['CREATED', 'PAID', 'FAILED', 'CANCELLED'].includes(status)) break;
      sleep(0.5);
      const result = http.get(`${BASE}/api/voucher-order/result/${requestId}`, {
        headers: { Authorization: `Bearer ${token}` },
        tags: { name: 'result' },
      });
      if (result.status === 200) {
        status = result.json().data.status;
      }
    }
  }
  sleep(0.1);
}
