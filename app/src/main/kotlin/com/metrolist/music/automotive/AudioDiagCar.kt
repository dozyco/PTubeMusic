/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.automotive

import android.car.Car
import android.car.VehicleGear
import android.car.VehiclePropertyIds
import android.car.drivingstate.CarUxRestrictionsManager
import android.car.hardware.CarPropertyValue
import android.car.hardware.property.CarPropertyManager
import android.car.media.CarAudioManager
import android.content.Context
import android.content.pm.PackageManager

/**
 * 오디오 진단용 차량 상태(기어, 주행/정차)와 차량 오디오 기능 플래그.
 *
 * android.car 는 차량(AAOS)에만 있는 선택 라이브러리라, 이 클래스는 [isSupported] 가
 * true 일 때만 로드해야 한다. 권한이 없거나 OEM 이 막아 둔 항목은 조용히 "?" 로 남긴다.
 * 사용하는 권한: CAR_POWERTRAIN(normal) — 기어. UX 제한과 오디오 기능 조회는 권한이 필요 없다.
 */
internal class AudioDiagCar(
    private val context: Context,
    private val onEvent: (String) -> Unit,
) {
    @Volatile
    var gear: String = "?"
        private set

    @Volatile
    var driving: String = "?"
        private set

    private var car: Car? = null
    private var propertyManager: CarPropertyManager? = null
    private var uxManager: CarUxRestrictionsManager? = null

    private val gearCallback =
        object : CarPropertyManager.CarPropertyEventCallback {
            override fun onChangeEvent(value: CarPropertyValue<*>) {
                val label = gearLabel(value.value as? Int)
                if (label != gear) {
                    gear = label
                    onEvent("기어: $label")
                }
            }

            override fun onErrorEvent(propertyId: Int, areaId: Int) {
                onEvent("기어 값 읽기 오류 (property=$propertyId)")
            }
        }

    /**
     * 생명주기 리스너를 넘기는 오버로드를 쓴다. 리스너 없는 createCar(Context) 는 CarService 가
     * 재시작되면 클라이언트 프로세스(음악 앱)를 종료시킨다.
     */
    fun start() {
        val connected =
            runCatching {
                Car.createCar(context, null, Car.CAR_WAIT_TIMEOUT_DO_NOT_WAIT) { c, ready ->
                    if (ready) {
                        subscribe(c)
                    } else {
                        propertyManager = null
                        uxManager = null
                        gear = "?"
                        driving = "?"
                        onEvent("차량 서비스 연결 끊김 (재연결 대기)")
                    }
                }
            }.getOrNull()
        if (connected == null) {
            onEvent("차량 API 연결 실패")
            return
        }
        car = connected
    }

    private fun subscribe(connected: Car) {
        runCatching {
            val pm = connected.getCarManager(Car.PROPERTY_SERVICE) as CarPropertyManager
            propertyManager = pm
            pm.registerCallback(gearCallback, VehiclePropertyIds.GEAR_SELECTION, CarPropertyManager.SENSOR_RATE_ONCHANGE)
        }.onFailure { onEvent("기어 구독 불가: ${it.javaClass.simpleName} ${it.message.orEmpty()}") }

        runCatching {
            val ux = connected.getCarManager(Car.CAR_UX_RESTRICTION_SERVICE) as CarUxRestrictionsManager
            uxManager = ux
            driving = drivingLabel(ux.currentCarUxRestrictions?.isRequiresDistractionOptimization)
            ux.registerListener { restrictions ->
                val label = drivingLabel(restrictions.isRequiresDistractionOptimization)
                if (label != driving) {
                    driving = label
                    onEvent("주행 상태: $label")
                }
            }
        }.onFailure { onEvent("주행 상태 구독 불가: ${it.javaClass.simpleName}") }
    }

    /** 차량 오디오 기능 플래그. 판정에 쓰는 전제(OEM 덕킹 서비스 사용 여부 등)를 리포트에 남긴다. */
    fun audioFeatureSummary(): String {
        val audio = runCatching { car?.getCarManager(Car.AUDIO_SERVICE) as? CarAudioManager }.getOrNull()
            ?: return "차량 오디오 서비스 조회 불가"
        val features =
            listOf(
                1 to "dynamic routing",
                2 to "volume group muting",
                3 to "OEM audio service",
                4 to "volume group events",
                5 to "audio mirroring",
            )
        return features.joinToString(", ") { (id, name) ->
            val value = runCatching { audio.isAudioFeatureEnabled(id).toString() }.getOrElse { "n/a" }
            "$name=$value"
        }
    }

    fun stop() {
        runCatching { propertyManager?.unregisterCallback(gearCallback) }
        runCatching { uxManager?.unregisterListener() }
        runCatching { car?.disconnect() }
        car = null
    }

    private fun gearLabel(value: Int?): String =
        when (value) {
            VehicleGear.GEAR_PARK -> "P"
            VehicleGear.GEAR_REVERSE -> "R"
            VehicleGear.GEAR_NEUTRAL -> "N"
            VehicleGear.GEAR_DRIVE -> "D"
            null -> "?"
            else -> "기타($value)"
        }

    private fun drivingLabel(requiresDo: Boolean?): String =
        when (requiresDo) {
            true -> "주행"
            false -> "정차"
            null -> "?"
        }

    companion object {
        fun isSupported(context: Context): Boolean =
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)
    }
}
