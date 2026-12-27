import io, sys

p = 'TrackerRegistry.kt'
s = io.open(p, encoding='utf-8').read()


def rep(old, new):
    global s
    assert s.count(old) == 1, (s.count(old), old[:60])
    s = s.replace(old, new)


rep('''    /** 摇动一次能维持的时长（毫秒）。Create 的手摇也是"摇一下就撑一会儿"。 */
    private val crankBoostMillis: Long = 3_000L''',
    '''    /** 摇动一次算动力源的时长（毫秒），来自 config.yml 的 crank-active-seconds。 */
    private val crankBoostMillis: Long get() = MuCreateSettings.crankActiveMillis''')

rep('''                    active = !type.needsWater || wateredState[key] == true,''',
    '''                    // active 的语义：水车 = 挨着水；曲柄 = 被摇后的有效期内；其余恒 true
                    active = when {
                        type.needsWater -> wateredState[key] == true
                        type == GearType.CRANK -> isCranking(a.world, a.x, a.y, a.z)
                        else -> true
                    },''')

io.open(p, 'w', encoding='utf-8').write(s)
print('ok')
