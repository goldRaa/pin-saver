package com.pinsaver

/**
 * Ідентифікатори нотифікацій. Прогрес (foreground) завжди має один ID,
 * а кожен завершений результат отримує власний унікальний ID, щоб кілька
 * незалежних завантажень не перезаписували нотифікації одне одного.
 */
object NotificationIds {
    const val FOREGROUND_ID = 1
    const val RESULT_ID_BASE = 2000
    const val RESULT_ID_RANGE = 1000

    fun resultId(sequence: Int): Int =
        RESULT_ID_BASE + Math.floorMod(sequence, RESULT_ID_RANGE)
}
