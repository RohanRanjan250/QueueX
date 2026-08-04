-- Atomically reserve one unit. Nothing can run between the checks and the writes.
-- KEYS[1] stock:{s}      units left (string int; missing = not initialised)
-- KEYS[2] buyers:{s}     hash userId -> "rid|expiresAtMs" for live (HOLD/PAID) reservations
-- KEYS[3] holds:{s}      zset rid -> expiresAtMs
-- KEYS[4] res:{s}:<rid>  hash for the new reservation
-- KEYS[5] events:{s}     stream consumed by the Postgres order writer
-- KEYS[6] idem:{s}:...   idempotency record "rid|expiresAtMs"
-- KEYS[7] paused:{s}     present while recovering
-- KEYS[8] sale:{s}       sale config hash
-- KEYS[9] q:admitted:{s} zset of outstanding purchase tokens
-- KEYS[10] stats:{s}     counters for the dashboard
-- ARGV[1] userId, ARGV[2] new reservationId, ARGV[3] idempotency TTL seconds
-- Returns {code, rid, expiresAtMs, stockLeft}
--   1 OK, 3 REPLAY, 2 ALREADY_HAVE_ONE, -1 SOLD_OUT, -3 NOT_READY, -4 PAUSED, -6 ENDED

local function now_ms()
  local t = redis.call('TIME')
  return tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
end
local function split(v)
  local i = string.find(v, '|', 1, true)
  return string.sub(v, 1, i - 1), string.sub(v, i + 1)
end

local user, rid = ARGV[1], ARGV[2]

local prev = redis.call('GET', KEYS[6])
if prev then
  local r, e = split(prev)
  return {3, r, e, '-1'}
end
if redis.call('EXISTS', KEYS[7]) == 1 then return {-4, '', '0', '-1'} end
local stockRaw = redis.call('GET', KEYS[1])
if not stockRaw then return {-3, '', '0', '-1'} end

local now = now_ms()
local ends = redis.call('HGET', KEYS[8], 'ends_at_ms')
if ends and ends ~= '' and now > tonumber(ends) then return {-6, '', '0', '-1'} end

local existing = redis.call('HGET', KEYS[2], user)
if existing then
  redis.call('HINCRBY', KEYS[10], 'reserve_dup', 1)
  local r, e = split(existing)
  return {2, r, e, '-1'}
end

local stock = tonumber(stockRaw)
if stock <= 0 then
  redis.call('HINCRBY', KEYS[10], 'reserve_soldout', 1)
  return {-1, '', '0', '0'}
end

local holdMs = tonumber(redis.call('HGET', KEYS[8], 'hold_ms'))
local price = redis.call('HGET', KEYS[8], 'price_paise')
local exp = string.format('%d', now + holdMs)
local nowS = string.format('%d', now)

redis.call('DECR', KEYS[1])
redis.call('HSET', KEYS[2], user, rid .. '|' .. exp)
redis.call('ZADD', KEYS[3], exp, rid)
redis.call('HSET', KEYS[4], 'user', user, 'status', 'HOLD', 'expires_at', exp,
           'created_at', nowS, 'amount', price)
redis.call('XADD', KEYS[5], '*', 'type', 'RESERVED', 'rid', rid, 'user', user,
           'amount', price, 'expires_at', exp, 'at', nowS)
redis.call('SET', KEYS[6], rid .. '|' .. exp, 'EX', tonumber(ARGV[3]))
redis.call('ZREM', KEYS[9], user)
redis.call('HINCRBY', KEYS[10], 'reserve_ok', 1)
return {1, rid, exp, string.format('%d', stock - 1)}
