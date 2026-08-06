-- Entries a consumer group has not finished: pending (delivered, unacked) + lag (not yet delivered).
-- KEYS[1] stream, ARGV[1] group. Returns 0 if the stream or group does not exist.
local ok, groups = pcall(redis.call, 'XINFO', 'GROUPS', KEYS[1])
if not ok then return 0 end
for _, g in ipairs(groups) do
  local name, pending, lag
  for i = 1, #g, 2 do
    if g[i] == 'name' then name = g[i + 1]
    elseif g[i] == 'pending' then pending = g[i + 1]
    elseif g[i] == 'lag' then lag = g[i + 1] end
  end
  if name == ARGV[1] then
    -- lag is unknown after deletions; assume the worst rather than report "caught up"
    if type(lag) ~= 'number' then lag = redis.call('XLEN', KEYS[1]) end
    return (pending or 0) + lag
  end
end
return 0
