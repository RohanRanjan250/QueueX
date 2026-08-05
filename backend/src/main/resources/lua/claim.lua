-- Swap a queue position for a purchase-token slot, once that position is being served.
-- KEYS[1] q:serving:{s}, KEYS[2] q:admitted:{s} (zset user -> token expiry),
-- KEYS[3] q:ticks:{s} (zset tickSecond -> serving after that tick), KEYS[4] q:tickclaims:{s},
-- KEYS[5] paused:{s}, KEYS[6] qevents:{s}, KEYS[7] soldout:{s}
-- ARGV[1] userId, ARGV[2] position, ARGV[3] purchase token TTL ms
-- Returns {code, value}
--   1 admitted (value = token expiry ms), 2 already holds a live token (value = its expiry),
--   0 not your turn yet (value = serving), -1 SOLD_OUT, -4 PAUSED

local function now_ms()
  local t = redis.call('TIME')
  return tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
end

if redis.call('EXISTS', KEYS[5]) == 1 then return {-4, '0'} end
if redis.call('EXISTS', KEYS[7]) == 1 then return {-1, '0'} end
local serving = tonumber(redis.call('GET', KEYS[1]) or '0')
local p = tonumber(ARGV[2])
if p > serving then return {0, string.format('%d', serving)} end

local now = now_ms()
local cur = redis.call('ZSCORE', KEYS[2], ARGV[1])
if cur and tonumber(cur) > now then return {2, cur} end

local exp = string.format('%d', now + tonumber(ARGV[3]))
redis.call('ZADD', KEYS[2], exp, ARGV[1])
if not cur then
  -- credit the claim to the tick that admitted this position
  local t = redis.call('ZRANGEBYSCORE', KEYS[3], p, '+inf', 'LIMIT', 0, 1)
  if t[1] then redis.call('HINCRBY', KEYS[4], t[1], 1) end
end
redis.call('XADD', KEYS[6], '*', 'type', 'ADMITTED', 'user', ARGV[1], 'pos', ARGV[2],
           'serving', string.format('%d', serving), 'at', string.format('%d', now))
return {1, exp}
