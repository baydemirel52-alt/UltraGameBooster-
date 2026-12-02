package com.selim.ultragameengine

/**
 * Isıya göre ekran yenileme hızı (Hz) basamağını yöneten sade bir sürücü.
 *
 * Amaç: cihaz donanımın sert ısı korumasına (ani FPS çöküşü) çarpmadan ÖNCE yükü kademeli azaltmak,
 * serinleyince de yavaşça geri çıkmak. Samsung GOS'un yaptığı işin sakin ve kullanıcının kontrolündeki hali.
 *
 * Bilerek Android'e bağımlı değildir (saf mantık): tek başına test edilebilir.
 *
 * Isı baskısı (pressure): 0 = serin, 1.0 = sistemin "ciddi kısma" eşiği.
 *  - baskı >= DOWN_AT  → bir basamak aşağı (en az 15 sn arayla; baskı >= 1.0 ise 8 sn)
 *  - baskı <= UP_AT    → yeterince uzun süre serin kalırsa bir basamak yukarı
 *  - arası             → bekle (histerezis: sürekli aşağı-yukarı salınımı önler)
 * Yukarı çıkıştan hemen sonra tekrar ısınılırsa bir sonraki çıkış için bekleme süresi ikiye katlanır.
 */
class ThermalGovernor(levelsHz: List<Int>, ceilingHz: Int, floorHz: Int = 0) {

    companion object {
        const val DOWN_AT = 0.85f
        const val UP_AT = 0.65f

        // Sabit FPS modunun inebileceği en düşük Hz. Bunun altındaki basamaklar hiç kullanılmaz.
        const val MIN_STABLE_HZ = 90

        // Alt sınırın üstünde en az iki basamak varsa kademeli iniş/çıkış yapılabilir.
        fun hasRoomToStep(levelsHz: List<Int>): Boolean =
            levelsHz.distinct().count { it >= MIN_STABLE_HZ } > 1

        private const val DOWN_SPACING_MS = 15_000L
        private const val DOWN_SPACING_CRITICAL_MS = 8_000L
        private const val MIN_HOLD_MS = 45_000L
        private const val BASE_UP_HOLD_MS = 60_000L
        private const val MAX_UP_HOLD_MS = 240_000L
        private const val FLAP_WINDOW_MS = 180_000L
        private const val RESET_AFTER_MS = 300_000L
    }

    // floorHz altındaki basamaklar elenir. Hepsi eleniyorsa (alt sınır hiçbirine uymuyorsa) elemeden vazgeçilir.
    private val levels: List<Int> = levelsHz.distinct().sorted().let { all ->
        all.filter { it >= floorHz }.ifEmpty { all }
    }

    // Kullanıcının seçtiği tavan basamağın indeksi (0/negatif tavan = cihazın en yüksek hızı).
    private val maxIndex: Int = if (ceilingHz <= 0) {
        levels.lastIndex
    } else {
        levels.indexOfLast { it <= ceilingHz }.coerceAtLeast(0)
    }

    private var index: Int = maxIndex
    private var started = false
    private var lastChangeMs = 0L
    private var coolSinceMs = -1L
    private var upHoldMs = BASE_UP_HOLD_MS
    private var lastMoveWasUp = false

    init {
        require(levels.isNotEmpty()) { "En az bir Hz basamağı gerekir" }
    }

    val currentHz: Int get() = levels[index]
    val ceilingHz: Int get() = levels[maxIndex]
    val canStep: Boolean get() = levels.size > 1 && maxIndex > 0

    /**
     * Yeni bir ölçüm işler. Hz değişmesi gerekiyorsa yeni değeri döndürür, gerekmiyorsa null.
     * İlk çağrıda saat başlar: oyun yüklenirken hemen müdahale edilmez.
     */
    fun update(nowMs: Long, pressure: Float): Int? {
        if (!started) {
            started = true
            lastChangeMs = nowMs
        }
        val sinceChange = nowMs - lastChangeMs

        if (pressure >= DOWN_AT) {
            coolSinceMs = -1L
            val spacing = if (pressure >= 1f) DOWN_SPACING_CRITICAL_MS else DOWN_SPACING_MS
            if (index > 0 && sinceChange >= spacing) {
                // Yeni çıkılan basamaktan hemen dönüldü: bir sonraki çıkışı geciktir.
                if (lastMoveWasUp && sinceChange < FLAP_WINDOW_MS) {
                    upHoldMs = (upHoldMs * 2).coerceAtMost(MAX_UP_HOLD_MS)
                }
                index--
                lastMoveWasUp = false
                lastChangeMs = nowMs
                return levels[index]
            }
            return null
        }

        if (pressure <= UP_AT) {
            if (coolSinceMs < 0) coolSinceMs = nowMs
            if (index < maxIndex && nowMs - coolSinceMs >= upHoldMs && sinceChange >= MIN_HOLD_MS) {
                index++
                lastMoveWasUp = true
                lastChangeMs = nowMs
                coolSinceMs = nowMs // bir sonraki çıkış için yeniden serin kalma süresi dolmalı
                return levels[index]
            }
            // Tavanda uzun süre sorunsuz kalındıysa bekleme süresini başa al.
            if (index == maxIndex && sinceChange >= RESET_AFTER_MS) upHoldMs = BASE_UP_HOLD_MS
            return null
        }

        // Histerezis bandı: ne in ne çık; serin kalma sayacı sıfırlanır.
        coolSinceMs = -1L
        return null
    }
}
