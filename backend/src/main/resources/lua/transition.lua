-- Compare-and-set a reservation out of HOLD. Payment and expiry race here and only one wins.
-- KEYS[1] res:{s}:<rid>, KEYS[2] stock:{s}, KEYS[3] buyers:{s}, KEYS[4] holds:{s},
-- KEYS[5] events:{s}, KEYS[6] paused:{s}, KEYS[7] stats:{s}
-- ARGV[1] target: PAID | EXPIRED | VOID
-- ARGV[2] reservationId
-- ARGV[3] gateway payment id (PAID only, else '')
-- ARGV[4] '1' = only expire if the hold is actually due (sweeper)
-- ARGV[5] reason (VOID only, else '')
-- Returns {code, status}
--   1 transitioned, 2 already in that state (idempotent repeat), 0 lost (current status returned),
--  -1 reservation missing, -4 paused
-- PAID and EXPIRED run only from HOLD. VOID (the Postgres backstop) also voids a PAID
-- reservation, whose payment is then refunded. VOID never returns stock: recovery recomputes it.

local function now_ms()
  local t = redis.call('TIME')
  return tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
end

local target, rid = ARGV[1], ARGV[2]
local status = redis.call('HGET', KEYS[1], 'status')
if not status then return {-1, 'MISSING'} end
if target ~= 'VOID' and redis.call('EXISTS', KEYS[6]) == 1 then return {-4, status} end

if status == 'HOLD' or (target == 'VOID' and status == 'PAID') then
  local now = now_ms()
  if target == 'EXPIRED' and ARGV[4] == '1' then
    if tonumber(redis.call('HGET', KEYS[1], 'expires_at')) > now then return {0, 'NOT_DUE'} end
  end
  local user = redis.call('HGET', KEYS[1], 'user')
  local nowS = string.format('%d', now)
  redis.call('HSET', KEYS[1], 'status', target)
  redis.call('ZREM', KEYS[4], rid)
  if target == 'PAID' then
    redis.call('HSET', KEYS[1], 'payment_id', ARGV[3], 'paid_at', nowS)
    redis.call('HINCRBY', KEYS[7], 'paid', 1)
  else
    local b = redis.call('HGET', KEYS[3], user)
    if b and string.sub(b, 1, #rid) == rid then redis.call('HDEL', KEYS[3], user) end
    if target == 'EXPIRED' then
      redis.call('INCR', KEYS[2])
      redis.call('HINCRBY', KEYS[7], 'expired', 1)
    else
      redis.call('HSET', KEYS[1], 'void_reason', ARGV[5])
      redis.call('HINCRBY', KEYS[7], 'voided', 1)
      if status == 'PAID' then redis.call('HINCRBY', KEYS[7], 'paid', -1) end
    end
  end
  local paymentId = ARGV[3]
  if paymentId == '' then paymentId = redis.call('HGET', KEYS[1], 'payment_id') or '' end
  redis.call('XADD', KEYS[5], '*', 'type', target, 'rid', rid, 'user', user,
             'payment_id', paymentId, 'reason', ARGV[5],
             'amount', redis.call('HGET', KEYS[1], 'amount'),
             'expires_at', redis.call('HGET', KEYS[1], 'expires_at'), 'at', nowS)
  return {1, target}
end

if status == 'PAID' and target == 'PAID' then
  if redis.call('HGET', KEYS[1], 'payment_id') == ARGV[3] then return {2, 'PAID'} end
  return {0, 'PAID_BY_OTHER_PAYMENT'}
end
if status == target then return {2, status} end
return {0, status}
