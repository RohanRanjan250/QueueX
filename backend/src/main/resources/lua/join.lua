-- Join the queue. Idempotent per user: joining again returns the same position.
-- KEYS[1] q:seq:{s}, KEYS[2] q:pos:{s}, KEYS[3] sale:{s}, KEYS[4] paused:{s},
-- KEYS[5] qevents:{s}, KEYS[6] soldout:{s}, KEYS[7] stats:{s}
-- ARGV[1] userId
-- ARGV[2] position from the user's own signed queue token ('' if none). Lets a user keep
--         their place if Redis lost their entry in a crash.
-- Returns {code, value}
--   1 position (new or existing), 2 position re-seated from token,
--  -1 SOLD_OUT, -3 NOT_READY, -4 PAUSED, -5 TOO_EARLY (value = startsAtMs), -6 ENDED

local function now_ms()
  local t = redis.call('TIME')
  return tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
end

if redis.call('EXISTS', KEYS[4]) == 1 then return {-4, '0'} end
local starts = redis.call('HGET', KEYS[3], 'starts_at_ms')
if not starts then return {-3, '0'} end
local now = now_ms()
if now < tonumber(starts) then return {-5, starts} end
local ends = redis.call('HGET', KEYS[3], 'ends_at_ms')
if ends and ends ~= '' and now > tonumber(ends) then return {-6, '0'} end

local user = ARGV[1]
local p = redis.call('HGET', KEYS[2], user)
if p then return {1, p} end
if redis.call('EXISTS', KEYS[6]) == 1 then return {-1, '0'} end

local nowS = string.format('%d', now)
if ARGV[2] ~= '' then
  local cp = tonumber(ARGV[2])
  redis.call('HSET', KEYS[2], user, ARGV[2])
  if cp > tonumber(redis.call('GET', KEYS[1]) or '0') then redis.call('SET', KEYS[1], ARGV[2]) end
  redis.call('XADD', KEYS[5], '*', 'type', 'JOINED', 'user', user, 'pos', ARGV[2], 'at', nowS)
  return {2, ARGV[2]}
end

local n = redis.call('INCR', KEYS[1])
local nS = string.format('%d', n)
redis.call('HSET', KEYS[2], user, nS)
redis.call('XADD', KEYS[5], '*', 'type', 'JOINED', 'user', user, 'pos', nS, 'at', nowS)
redis.call('HINCRBY', KEYS[7], 'join', 1)
return {1, nS}
