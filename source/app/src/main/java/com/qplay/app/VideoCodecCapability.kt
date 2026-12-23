package com.qplay.app

import android.content.Context
import com.andrerinas.openheadunit.decoder.VideoDecoder

/**
 * 本机视频解码能力门禁。
 *
 * <p>恩智浦 i.MX 等车机只有 H.264 硬解；即使系统 MediaCodecList 误报（或历史上用户手动
 * 选过 H.265），也不能把 HEVC 码流交给不存在的硬解。四条投屏协议（CarLink / CarLife /
 * HiCar / CarPlay）在协商或建解码器前统一查这里。
 */
object VideoCodecCapability {

    /** 本机是否只能走 H.264：NXP profile 硬约束，或系统没有硬件 HEVC 解码器。 */
    @JvmStatic
    fun isH264Only(ctx: Context): Boolean =
        DeviceProfiles.resolve(ctx).forceH264Only ||
            DeviceProfiles.isNxpHardware() ||
            !VideoDecoder.isHevcSupported()

    /** 是否允许协商/解码 H.265。 */
    @JvmStatic
    fun canUseHevc(ctx: Context): Boolean = !isH264Only(ctx)

    /** 不看机型 profile，只看系统是否有硬件 HEVC 解码器（CarPlay 等无 Context 的媒体层用）。 */
    @JvmStatic
    fun isHevcHardwareSupported(): Boolean = VideoDecoder.isHevcSupported()
}