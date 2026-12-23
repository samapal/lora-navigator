package com.example.loranav.maps

import java.io.File

/**
 * Абстракция источника DEM (revизия 3.1).
 *
 * Цепочка: [MapterhornDemProvider] (основной) → [OpenTopoDataDemProvider]
 * (fallback) → Open-Meteo (ветка enabled=false, из активной цепочки исключён).
 *
 * Провайдеры умеют две вещи, и это РАЗНЫЕ результаты:
 *  • [fetchTiles] — пишет стандартные 256px тайлы в staging `dem/`;
 *  • [sampleGrid] — строит сетку высот для `dem_grid.bin`.
 *
 * Mapterhorn умеет и то, и другое (сетка семплируется из скачанных dem/);
 * OpenTopoData умеет только сетку (растра нет) — см. [DemResult.GridData].
 */
interface DemProvider {

    /** Имя источника для логов/отчёта. */
    val name: String

    /** Идентификатор в v2-заголовке dem_grid (≤15 символов + zero-pad). */
    val sourceId: String

    /** Включён ли источник в активную цепочку. */
    val enabled: Boolean

    /**
     * Скачать растровые тайлы в staging `dem/`.
     *
     * @return [DemResult.TilesWritten] с числом записанных тайлов;
     *   [DemResult.Failed] — источник недоступен/заблокирован.
     */
    suspend fun fetchTiles(staging: File, lat0: Double, lon0: Double, sizeKm: Double): DemResult

    /**
     * Построить сетку высот для `dem_grid.bin`.
     *
     * @param zoom зум DEM, из которого семплируются высоты (N3: передаётся
     *   вызывающим явно — «магических» констант внутри провайдера нет).
     * @return сетка row0=СЕВЕР либо [DemResult.Failed].
     */
    suspend fun sampleGrid(
        lat0: Double,
        lon0: Double,
        sizeKm: Double,
        zoom: Int,
    ): DemResult.GridData
}

/** Результат работы провайдера. */
sealed interface DemResult {

    /**
     * Растр записан: [tilesWritten] — число тайлов в staging `dem/`.
     *
     * BUG-6 FIX: добавлены честные счётчики ok404/failed для диагностики.
     * ok404 — зарезервирован для z>12 (в текущем плане родителей z9..12 он должен быть 0).
     * failed — сетевые ошибки, сбои декодирования, 404 при z≤12 (SPEC A).
     */
    data class TilesWritten(
        val tilesWritten: Int,
        val partial: Boolean,
        val ok404: Int = 0,
        val failed: Int = 0,
    ) : DemResult

    /**
     * Сетка высот готова. Растр может отсутствовать (fallback OpenTopoData):
     * тогда 3D/hillshade строится из сетки, а слой горизонталей скрывается.
     *
     * НЕ data class: внутри [FloatArray], а.equals/hashCode по ссылке давали
     * бы ложные desiguals при одинаковом содержимом.
     */
    class GridData(
        val gridN: Int,
        /** row0 = СЕВЕР; NaN = no-data. */
        val heights: FloatArray,
        val geometry: DemRaster.GridGeometry,
        val sourceId: String,
        /** Доля успешно полученных точек (0..1). */
        val coverage: Float,
    ) : DemResult

    /**
     * Источник не отдал данные. [reason] идёт в lastError/бейдж.
     *
     * BUG-6 FIX: добавлены ok404/failed для честной диагностики.
     */
    data class Failed(
        val reason: String,
        val tripped: Boolean = false,
        val ok404: Int = 0,
        val failed: Int = 0,
    ) : DemResult
}

/** Минимальное покрытие сетки, при котором Partial-результат ещё годится в коммит. */
const val MIN_GRID_COVERAGE = 0.25f