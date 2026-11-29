package com.example.edgepanel

/**
 * Список закреплённых приложений. В SharedPreferences лежит одной строкой через запятую:
 * формат совпадает с прежними версиями, поэтому менять его нельзя (закрепы пропадут).
 * Здесь нет обращений к Android, поэтому логика проверяется обычными unit-тестами.
 */
object Pins {

    fun parse(raw: String?): List<String> =
        (raw ?: "").split(",").filter { it.isNotEmpty() }

    fun serialize(list: List<String>): String = list.joinToString(",")

    fun add(list: List<String>, pkg: String): List<String> = (list + pkg).distinct()

    fun remove(list: List<String>, pkg: String): List<String> = list.filter { it != pkg }

    /** Возвращает закреп на прежнее место (для «Отменить»). Если он уже есть в списке, список не меняется. */
    fun insert(list: List<String>, index: Int, pkg: String): List<String> {
        if (pkg in list) return list
        val at = index.coerceIn(0, list.size)
        return list.subList(0, at) + pkg + list.subList(at, list.size)
    }
}
