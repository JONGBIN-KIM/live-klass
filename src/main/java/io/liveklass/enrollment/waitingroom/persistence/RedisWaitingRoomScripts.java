package io.liveklass.enrollment.waitingroom.persistence;

import org.springframework.data.redis.core.script.DefaultRedisScript;

final class RedisWaitingRoomScripts {

    private static final String LUA_STATE_VALIDATION = """
            local MAX_EXACT_INTEGER = 9007199254740991
            local MAX_POLICY_VALUE = 1000000
            local MAX_REENTRY_SECONDS = 3600

            local function integer_in_range(value, minimum, maximum)
                if type(value) ~= 'string' and type(value) ~= 'number' then
                    return false
                end
                local number = tonumber(value)
                if not number or number ~= number or number == math.huge
                        or number == -math.huge then
                    return false
                end
                return number == math.floor(number)
                    and number >= minimum and number <= maximum
            end

            local function integer_text(value)
                return string.format('%.0f', tonumber(value))
            end

            local function valid_mode(value)
                return value == 'ON' or value == 'OFF'
            end

            local function valid_override(value)
                return value == 'AUTO' or value == 'FORCE_ON' or value == 'FORCE_OFF'
            end

            local function effective_mode(automatic_mode, manual_override)
                if manual_override == 'FORCE_ON' then return 'ON' end
                if manual_override == 'FORCE_OFF' then return 'OFF' end
                return automatic_mode
            end

            local function read_full_state(state_key)
                return redis.call('HMGET', state_key,
                    'mode', 'automatic_mode', 'manual_override',
                    'generation', 'policy_revision', 'issued', 'serving',
                    'admission_rate_per_second', 'burst_capacity',
                    'reentry_window_seconds', 'activated_at', 'updated_at',
                    'admission_credit_units', 'admission_refill_us',
                    'last_tick_second')
            end

            local function read_fence(fence_key)
                return redis.call('HMGET', fence_key, 'generation', 'policy_revision')
            end

            local function valid_fence(fence)
                return integer_in_range(fence[1], 0, MAX_EXACT_INTEGER)
                    and integer_in_range(fence[2], 1, MAX_EXACT_INTEGER)
            end

            local function valid_full_state(state)
                for index = 1, 15 do
                    if not state[index] then return false end
                end
                if not valid_mode(state[1]) or not valid_mode(state[2])
                        or not valid_override(state[3])
                        or state[1] ~= effective_mode(state[2], state[3]) then
                    return false
                end
                local minimum_generation = state[1] == 'ON' and 1 or 0
                if not integer_in_range(state[4], minimum_generation, MAX_EXACT_INTEGER)
                        or not integer_in_range(state[5], 1, MAX_EXACT_INTEGER)
                        or not integer_in_range(state[6], 0, MAX_EXACT_INTEGER)
                        or not integer_in_range(state[7], 0, MAX_EXACT_INTEGER)
                        or not integer_in_range(state[8], 1, MAX_POLICY_VALUE)
                        or not integer_in_range(state[9], 1, MAX_POLICY_VALUE)
                        or not integer_in_range(state[10], 1, MAX_REENTRY_SECONDS)
                        or not integer_in_range(state[11], state[1] == 'ON' and 1 or 0,
                            MAX_EXACT_INTEGER)
                        or not integer_in_range(state[12], 1, MAX_EXACT_INTEGER)
                        or not integer_in_range(state[13], 0, MAX_EXACT_INTEGER)
                        or not integer_in_range(state[14], 1, MAX_EXACT_INTEGER)
                        or not integer_in_range(state[15], 1, MAX_EXACT_INTEGER) then
                    return false
                end
                local issued = tonumber(state[6])
                local serving = tonumber(state[7])
                local activated_at = tonumber(state[11])
                local updated_at = tonumber(state[12])
                local credit = tonumber(state[13])
                local capacity = tonumber(state[9]) * 1000000
                return serving <= issued
                    and (activated_at == 0 or activated_at <= updated_at)
                    and credit <= capacity
            end

            local function state_matches_fence(state, fence)
                return valid_fence(fence)
                    and tonumber(state[4]) == tonumber(fence[1])
                    and tonumber(state[5]) == tonumber(fence[2])
            end

            local function snapshot_response(state)
                return table.concat({state[1], state[2], state[3], state[4], state[5],
                    state[6], state[7], state[8], state[9], state[10], state[11],
                    state[12]}, '|')
            end

            local function full_state_response(state)
                return table.concat(state, '|')
            end

            local function sync_active_indexes(mode, active_key, shadow_key, course_id)
                if mode == 'ON' then
                    local first = redis.call('SADD', active_key, course_id)
                    local second = redis.call('SADD', shadow_key, course_id)
                    return first == 1 or second == 1
                end
                local first = redis.call('SREM', active_key, course_id)
                local second = redis.call('SREM', shadow_key, course_id)
                return first == 1 or second == 1
            end

            """;

    static final DefaultRedisScript<String> SET_MANUAL_OVERRIDE_SCRIPT = script(
            LUA_STATE_VALIDATION + """
            local state_key = KEYS[1]
            local active_key = KEYS[2]
            local fence_key = KEYS[3]
            local shadow_active_key = KEYS[4]
            local course_id = ARGV[1]
            local requested_override = ARGV[2]
            local admission_rate = tonumber(ARGV[3])
            local burst_capacity = tonumber(ARGV[4])
            local reentry_seconds = tonumber(ARGV[5])
            local event_channel = ARGV[6]
            if not integer_in_range(course_id, 1, MAX_EXACT_INTEGER)
                    or not valid_override(requested_override)
                    or not integer_in_range(admission_rate, 1, MAX_POLICY_VALUE)
                    or not integer_in_range(burst_capacity, 1, MAX_POLICY_VALUE)
                    or not integer_in_range(reentry_seconds, 1, MAX_REENTRY_SECONDS) then
                return 'INVALID'
            end

            local redis_time = redis.call('TIME')
            local now_second = tonumber(redis_time[1])
            local now_microsecond = now_second * 1000000 + tonumber(redis_time[2])
            local state_exists = redis.call('EXISTS', state_key) == 1
            local fence_exists = redis.call('EXISTS', fence_key) == 1
            local state = read_full_state(state_key)
            local fence = read_fence(fence_key)
            local state_valid = state_exists and valid_full_state(state)
            local fence_valid = fence_exists and valid_fence(fence)
            local consistent = state_valid and fence_valid and state_matches_fence(state, fence)
            local clean_missing = not state_exists and not fence_exists
            local emergency_off = requested_override == 'FORCE_OFF'
            if (not consistent) and not clean_missing and not emergency_off then
                return 'INVALID'
            end

            local automatic_mode = state_valid and state[2] or 'OFF'
            local previous_override = state_valid and state[3] or 'AUTO'
            local previous_mode = state_valid and state[1] or 'OFF'
            local generation = state_valid and tonumber(state[4]) or 0
            local revision = state_valid and tonumber(state[5]) or 0
            if fence_valid then
                generation = math.max(generation, tonumber(fence[1]))
                revision = math.max(revision, tonumber(fence[2]))
            end
            if not consistent then
                generation = math.max(generation, now_microsecond)
                revision = math.max(revision, now_microsecond)
            end

            local issued = state_valid and tonumber(state[6]) or 0
            local serving = state_valid and tonumber(state[7]) or 0
            if serving > issued then issued = 0; serving = 0 end
            local activated_at = state_valid and tonumber(state[11]) or 0
            local updated_at = state_valid and tonumber(state[12]) or now_second
            local previous_rate = state_valid and tonumber(state[8]) or admission_rate
            local previous_burst = state_valid and tonumber(state[9]) or burst_capacity
            local previous_reentry = state_valid and tonumber(state[10]) or reentry_seconds
            local mode = effective_mode(automatic_mode, requested_override)
            local policy_changed = previous_rate ~= admission_rate
                or previous_burst ~= burst_capacity
                or previous_reentry ~= reentry_seconds
            local changed = not consistent or previous_override ~= requested_override
                or policy_changed or previous_mode ~= mode

            if not changed then
                local repaired_index = sync_active_indexes(
                    mode, active_key, shadow_active_key, course_id)
                if repaired_index then redis.call('PUBLISH', event_channel, course_id) end
                return snapshot_response(state)
            end
            if revision >= MAX_EXACT_INTEGER then return 'INVALID' end
            revision = revision + 1
            local mode_changed = previous_mode ~= mode
            if mode_changed and mode == 'ON' then
                if generation >= MAX_EXACT_INTEGER then return 'INVALID' end
                generation = generation + 1
                issued = 0
                serving = 0
                activated_at = now_second
            end
            updated_at = math.max(updated_at, now_second, activated_at)

            local credit = state_valid and tonumber(state[13]) or 0
            local refill = state_valid and tonumber(state[14]) or now_microsecond
            local last_tick = state_valid and tonumber(state[15]) or now_second
            if mode ~= 'ON' or mode_changed or policy_changed or not consistent then
                credit = 0
                refill = now_microsecond
                last_tick = now_second
            end
            redis.call('HSET', state_key,
                'mode', mode,
                'automatic_mode', automatic_mode,
                'manual_override', requested_override,
                'generation', integer_text(generation),
                'policy_revision', integer_text(revision),
                'issued', integer_text(issued),
                'serving', integer_text(serving),
                'admission_rate_per_second', integer_text(admission_rate),
                'burst_capacity', integer_text(burst_capacity),
                'reentry_window_seconds', integer_text(reentry_seconds),
                'activated_at', integer_text(activated_at),
                'updated_at', integer_text(updated_at),
                'admission_credit_units', integer_text(credit),
                'admission_refill_us', integer_text(refill),
                'last_tick_second', integer_text(last_tick))
            redis.call('HSET', fence_key,
                'generation', integer_text(generation),
                'policy_revision', integer_text(revision))
            sync_active_indexes(mode, active_key, shadow_active_key, course_id)
            redis.call('PUBLISH', event_channel, course_id)
            return snapshot_response(read_full_state(state_key))
            """);

    static final DefaultRedisScript<String> SET_AUTOMATIC_MODE_SCRIPT = script(
            LUA_STATE_VALIDATION + """
            local state_key = KEYS[1]
            local active_key = KEYS[2]
            local fence_key = KEYS[3]
            local shadow_active_key = KEYS[4]
            local course_id = ARGV[1]
            local requested_automatic_mode = ARGV[2]
            local default_rate = tonumber(ARGV[3])
            local default_burst = tonumber(ARGV[4])
            local default_reentry = tonumber(ARGV[5])
            local event_channel = ARGV[6]
            if not integer_in_range(course_id, 1, MAX_EXACT_INTEGER)
                    or not valid_mode(requested_automatic_mode)
                    or not integer_in_range(default_rate, 1, MAX_POLICY_VALUE)
                    or not integer_in_range(default_burst, 1, MAX_POLICY_VALUE)
                    or not integer_in_range(default_reentry, 1, MAX_REENTRY_SECONDS) then
                return 'INVALID'
            end

            local redis_time = redis.call('TIME')
            local now_second = tonumber(redis_time[1])
            local now_microsecond = now_second * 1000000 + tonumber(redis_time[2])
            local state_exists = redis.call('EXISTS', state_key) == 1
            local fence_exists = redis.call('EXISTS', fence_key) == 1
            local state = read_full_state(state_key)
            local fence = read_fence(fence_key)
            if state_exists ~= fence_exists then return 'INVALID' end
            if state_exists and (not valid_full_state(state)
                    or not state_matches_fence(state, fence)) then
                return 'INVALID'
            end

            local previous_automatic = state_exists and state[2] or 'OFF'
            local manual_override = state_exists and state[3] or 'AUTO'
            local previous_mode = state_exists and state[1] or 'OFF'
            local generation = state_exists and tonumber(state[4]) or now_microsecond
            local revision = state_exists and tonumber(state[5]) or now_microsecond
            local issued = state_exists and tonumber(state[6]) or 0
            local serving = state_exists and tonumber(state[7]) or 0
            local admission_rate = state_exists and tonumber(state[8]) or default_rate
            local burst_capacity = state_exists and tonumber(state[9]) or default_burst
            local reentry_seconds = state_exists and tonumber(state[10]) or default_reentry
            local activated_at = state_exists and tonumber(state[11]) or 0
            local updated_at = state_exists and tonumber(state[12]) or now_second
            local credit = state_exists and tonumber(state[13]) or 0
            local refill = state_exists and tonumber(state[14]) or now_microsecond
            local last_tick = state_exists and tonumber(state[15]) or now_second
            local mode = effective_mode(requested_automatic_mode, manual_override)
            local changed = not state_exists or previous_automatic ~= requested_automatic_mode
                or previous_mode ~= mode

            if not changed then
                local repaired_index = sync_active_indexes(
                    mode, active_key, shadow_active_key, course_id)
                if repaired_index then redis.call('PUBLISH', event_channel, course_id) end
                return snapshot_response(state)
            end
            if revision >= MAX_EXACT_INTEGER then return 'INVALID' end
            revision = revision + 1
            local mode_changed = previous_mode ~= mode
            if mode_changed and mode == 'ON' then
                if generation >= MAX_EXACT_INTEGER then return 'INVALID' end
                generation = generation + 1
                issued = 0
                serving = 0
                activated_at = now_second
            end
            if mode ~= 'ON' or mode_changed then
                credit = 0
                refill = now_microsecond
                last_tick = now_second
            end
            updated_at = math.max(updated_at, now_second, activated_at)
            redis.call('HSET', state_key,
                'mode', mode,
                'automatic_mode', requested_automatic_mode,
                'manual_override', manual_override,
                'generation', integer_text(generation),
                'policy_revision', integer_text(revision),
                'issued', integer_text(issued),
                'serving', integer_text(serving),
                'admission_rate_per_second', integer_text(admission_rate),
                'burst_capacity', integer_text(burst_capacity),
                'reentry_window_seconds', integer_text(reentry_seconds),
                'activated_at', integer_text(activated_at),
                'updated_at', integer_text(updated_at),
                'admission_credit_units', integer_text(credit),
                'admission_refill_us', integer_text(refill),
                'last_tick_second', integer_text(last_tick))
            redis.call('HSET', fence_key,
                'generation', integer_text(generation),
                'policy_revision', integer_text(revision))
            sync_active_indexes(mode, active_key, shadow_active_key, course_id)
            redis.call('PUBLISH', event_channel, course_id)
            return snapshot_response(read_full_state(state_key))
            """);

    static final DefaultRedisScript<String> FIND_SCRIPT = script(
            LUA_STATE_VALIDATION + """
            local state_key = KEYS[1]
            local fence_key = KEYS[2]
            local active_key = KEYS[3]
            local shadow_active_key = KEYS[4]
            local course_id = ARGV[1]
            if not integer_in_range(course_id, 1, MAX_EXACT_INTEGER) then return 'INVALID' end
            local state_exists = redis.call('EXISTS', state_key) == 1
            local fence_exists = redis.call('EXISTS', fence_key) == 1
            if not state_exists and not fence_exists then return 'MISSING' end
            if not state_exists or not fence_exists then return 'INVALID' end
            local state = read_full_state(state_key)
            local fence = read_fence(fence_key)
            if not valid_full_state(state) or not state_matches_fence(state, fence) then
                return 'INVALID'
            end
            sync_active_indexes(state[1], active_key, shadow_active_key, course_id)
            return full_state_response(state)
            """);

    static final DefaultRedisScript<String> RESOLVE_GATE_SCRIPT = script(
            LUA_STATE_VALIDATION + """
            local state_key = KEYS[1]
            local fence_key = KEYS[2]
            local active_key = KEYS[3]
            local shadow_active_key = KEYS[4]
            local course_id = ARGV[1]
            if not integer_in_range(course_id, 1, MAX_EXACT_INTEGER) then return 'INVALID' end
            local state_exists = redis.call('EXISTS', state_key) == 1
            local fence_exists = redis.call('EXISTS', fence_key) == 1
            if not state_exists and not fence_exists then
                if redis.call('SISMEMBER', active_key, course_id) == 1
                        or redis.call('SISMEMBER', shadow_active_key, course_id) == 1 then
                    return 'INVALID'
                end
                return 'MISSING'
            end
            if not state_exists or not fence_exists then return 'INVALID' end
            local state = read_full_state(state_key)
            local fence = read_fence(fence_key)
            if not valid_full_state(state) or not state_matches_fence(state, fence) then
                return 'INVALID'
            end
            return full_state_response(state)
            """);

    static final DefaultRedisScript<String> ISSUE_SCRIPT = script(
            LUA_STATE_VALIDATION + """
            local state_key = KEYS[1]
            local fence_key = KEYS[2]
            local active_key = KEYS[3]
            local shadow_active_key = KEYS[4]
            local course_id = ARGV[1]
            if not integer_in_range(course_id, 1, MAX_EXACT_INTEGER) then return 'INVALID' end
            local state = read_full_state(state_key)
            local fence = read_fence(fence_key)
            if not valid_full_state(state) or not state_matches_fence(state, fence) then
                return 'INVALID'
            end
            if state[1] ~= 'ON' then
                sync_active_indexes('OFF', active_key, shadow_active_key, course_id)
                return 'OFF'
            end
            sync_active_indexes('ON', active_key, shadow_active_key, course_id)
            if tonumber(state[6]) >= MAX_EXACT_INTEGER then return 'INVALID' end
            local redis_time = redis.call('TIME')
            local now_second = tonumber(redis_time[1])
            local queue_number = redis.call('HINCRBY', state_key, 'issued', 1)
            local updated_at = math.max(now_second, tonumber(state[12]))
            redis.call('HSET', state_key, 'updated_at', integer_text(updated_at))
            state = read_full_state(state_key)
            return snapshot_response(state) .. '|' .. integer_text(queue_number)
            """);

    static final DefaultRedisScript<String> ADMIT_SCRIPT = script(
            LUA_STATE_VALIDATION + """
            local state_key = KEYS[1]
            local grant_key = KEYS[2]
            local fence_key = KEYS[3]
            local active_key = KEYS[4]
            local shadow_active_key = KEYS[5]
            local expected_generation = tonumber(ARGV[1])
            local queue_number = tonumber(ARGV[2])
            local course_id = ARGV[3]
            if not integer_in_range(expected_generation, 1, MAX_EXACT_INTEGER)
                    or not integer_in_range(queue_number, 1, MAX_EXACT_INTEGER)
                    or not integer_in_range(course_id, 1, MAX_EXACT_INTEGER) then
                return 'INVALID'
            end
            local state = read_full_state(state_key)
            local fence = read_fence(fence_key)
            if not valid_full_state(state) or not state_matches_fence(state, fence) then
                return 'INVALID'
            end
            if state[1] ~= 'ON' or tonumber(state[4]) ~= expected_generation then
                sync_active_indexes(state[1], active_key, shadow_active_key, course_id)
                return 'CHANGED'
            end
            sync_active_indexes('ON', active_key, shadow_active_key, course_id)

            local redis_time = redis.call('TIME')
            local now_second = tonumber(redis_time[1])
            local now_microsecond = now_second * 1000000 + tonumber(redis_time[2])
            local now_millisecond = now_second * 1000 + math.floor(tonumber(redis_time[2]) / 1000)
            local existing_grant = redis.call('GET', grant_key)
            if existing_grant then
                local remaining_millis = redis.call('PTTL', grant_key)
                local outcome = remaining_millis > 0 and 'ADMITTED' or 'RETRY'
                return outcome .. '|' .. snapshot_response(state) .. '|'
                    .. integer_text(math.max(0, remaining_millis)) .. '|'
                    .. integer_text(now_millisecond)
            end
            if queue_number > tonumber(state[6]) or queue_number > tonumber(state[7]) then
                return 'WAIT|' .. snapshot_response(state) .. '|0|'
                    .. integer_text(now_millisecond)
            end

            local rate = tonumber(state[8])
            local capacity = tonumber(state[9]) * 1000000
            local credit = math.max(0, math.min(tonumber(state[13]), capacity))
            local last_refill = tonumber(state[14])
            if now_microsecond >= last_refill then
                local elapsed = now_microsecond - last_refill
                credit = math.min(capacity, credit + elapsed * rate)
                last_refill = now_microsecond
            end

            local outcome = 'WAIT'
            local remaining_millis = 0
            if credit >= 1000000 then
                local created = redis.call('SET', grant_key, '1', 'PX',
                    tonumber(state[10]) * 1000, 'NX')
                if created then
                    credit = credit - 1000000
                    outcome = 'GRANTED'
                    remaining_millis = redis.call('PTTL', grant_key)
                else
                    remaining_millis = redis.call('PTTL', grant_key)
                    outcome = remaining_millis > 0 and 'ADMITTED' or 'RETRY'
                end
            end
            redis.call('HSET', state_key,
                'admission_credit_units', integer_text(credit),
                'admission_refill_us', integer_text(last_refill))
            if outcome == 'GRANTED' then
                redis.call('HSET', state_key, 'updated_at',
                    integer_text(math.max(now_second, tonumber(state[12]))))
            end
            state = read_full_state(state_key)
            if remaining_millis <= 0 and outcome ~= 'WAIT' then
                outcome = 'RETRY'
                remaining_millis = 0
            end
            return outcome .. '|' .. snapshot_response(state) .. '|'
                .. integer_text(math.max(0, remaining_millis)) .. '|'
                .. integer_text(now_millisecond)
            """);

    static final DefaultRedisScript<String> TICK_SCRIPT = script(
            LUA_STATE_VALIDATION + """
            local state_key = KEYS[1]
            local active_key = KEYS[2]
            local fence_key = KEYS[3]
            local shadow_active_key = KEYS[4]
            local course_id = ARGV[1]
            if not integer_in_range(course_id, 1, MAX_EXACT_INTEGER) then return 'INVALID' end
            local state = read_full_state(state_key)
            local fence = read_fence(fence_key)
            if not valid_full_state(state) or not state_matches_fence(state, fence) then
                return 'INVALID'
            end
            if state[1] ~= 'ON' then
                sync_active_indexes('OFF', active_key, shadow_active_key, course_id)
                return 'OFF'
            end
            sync_active_indexes('ON', active_key, shadow_active_key, course_id)
            local redis_time = redis.call('TIME')
            local now_second = tonumber(redis_time[1])
            if now_second > tonumber(state[15]) then
                local serving = math.min(tonumber(state[6]),
                    tonumber(state[7]) + tonumber(state[8]))
                redis.call('HSET', state_key,
                    'serving', integer_text(serving),
                    'last_tick_second', integer_text(now_second),
                    'updated_at', integer_text(math.max(now_second, tonumber(state[12]))))
            end
            return snapshot_response(read_full_state(state_key))
            """);

    private RedisWaitingRoomScripts() {
    }

    private static DefaultRedisScript<String> script(String source) {
        return new DefaultRedisScript<>(source, String.class);
    }
}
