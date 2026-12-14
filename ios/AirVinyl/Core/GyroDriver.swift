//
//  GyroDriver.swift
//  AirVinyl
//
//  陀螺仪驱动：CMMotionManager 拿 yaw 角速度，去零点后换算成黑胶倍速。
//  和安卓版同一套手感参数：死区、启动/停止阈值、倒放需持续按住、反向甩盘刹车。
//

import CoreMotion
import Foundation

final class GyroDriver {

    static let targetRPM = 33.3333
    /// 当前基准转速：33⅓ 或 45（横屏 45 按钮会改它）
    var baseRPM: Double = targetRPM
    static let maxRate = 4.0

    // 手感常量（与安卓版一致）
    private let QUIET_DEV: Double = 0.050
    private let MOVE_JUMP: Double = 0.040
    private let STILL_OMEGA: Double = 0.040
    private let DEAD_RATE: Double = 0.050
    private let START_RATE: Double = 0.055
    private let STOP_RATE: Double = 0.012
    private let REVERSE_HOLD: TimeInterval = 0.400
    private let REVERSE_MIN_RATE: Double = 0.160
    private let BRAKE_SLOPE: Double = -5.0
    private let BRAKE_HOLD: TimeInterval = 0.900
    private let BRAKE_ALLOW_RATE: Double = 0.300
    private let BIAS_MAX_ABS: Double = 0.8

    private let motion = CMMotionManager()
    private let queue: OperationQueue = {
        let q = OperationQueue()
        q.name = "gyro-sensor"
        q.maxConcurrentOperationCount = 1
        q.qualityOfService = .userInteractive
        return q
    }()

    private(set) var registered = false
    private(set) var hz: Double = 0
    private var lastSampleTime: TimeInterval = 0
    private var sampleCount = 0
    private var hzWindowStart: TimeInterval = 0

    /// 原始角速度（已去零点、已滤波），单位 rad/s，顺时针为正
    private(set) var omega: Double = 0
    var bias: Double = 0
    var biasValid = false

    // 单极点低通的 alpha，设置页「响应」会改它：越小越跟手
    var smoothingAlpha: Double = 0.18

    private var filtered: Double = 0

    // 倍速状态机
    private var rate: Double = 0
    private var playDir = 0                 // 0=停 1=正放 -1=倒放（安卓同款状态机）
    private var reverseSince: TimeInterval?
    private var revPeak: Double = 0
    private var brakeUntil: TimeInterval = 0
    private var prevOmega: Double = 0
    private var lastRateTime: TimeInterval = 0
    private var slopeSmoothed: Double = 0

    /// 每次陀螺仪窗口更新都会回调（给诊断行 / 界面刷新用）
    var onUpdate: ((Double) -> Void)?

    // 校准
    private(set) var calibrating = false
    private var calSamples: [Double] = []
    private var calStart: TimeInterval = 0
    var calFailCount = 0
    var onCalibrationDone: ((Bool, Double) -> Void)?

    func start() {
        guard motion.isGyroAvailable, !registered else { return }
        motion.gyroUpdateInterval = 1.0 / 100.0
        motion.startGyroUpdates(to: queue) { [weak self] data, _ in
            guard let self, let d = data else { return }
            self.handle(rawWz: d.rotationRate.z, timestamp: d.timestamp)
        }
        registered = true
        lastSampleTime = 0
        hzWindowStart = 0
        sampleCount = 0
    }

    func stop() {
        guard registered else { return }
        motion.stopGyroUpdates()
        registered = false
        rate = 0
        omega = 0
        filtered = 0
        reverseSince = nil
        revPeak = 0
        brakeUntil = 0
        playDir = 0
        slopeSmoothed = 0
        prevOmega = 0
        lastRateTime = 0
        onUpdate?(0)
    }

    private func handle(rawWz: Double, timestamp: TimeInterval) {
        // 顺时针转动对应正倍速，所以取负
        let wz = -rawWz

        if lastSampleTime > 0 {
            let dt = timestamp - lastSampleTime
            if dt > 0 {
                sampleCount += 1
                hz = 1.0 / dt
            }
        }
        lastSampleTime = timestamp

        // 单极点低通，去掉手持抖动
        filtered += (wz - filtered) * smoothingAlpha

        if calibrating {
            if calStart == 0 { calStart = timestamp }
            guard timestamp - calStart > 0.15 else { return }   // 丢掉最初几帧
            calSamples.append(filtered)
            let spread = (calSamples.max() ?? 0) - (calSamples.min() ?? 0)
            if calSamples.count >= 20 && timestamp - calStart >= 0.40 {
                if spread <= 0.12 && abs((calSamples.reduce(0, +) / Double(calSamples.count))) <= 1.0 {
                    finishCalibration(ok: true)
                } else {
                    finishCalibration(ok: false)
                }
            }
            return
        }

        guard biasValid else { return }
        let prev = omega
        omega = filtered - bias

        // 斜率平滑 + 超前预测（和安卓一致，转起来更跟手）
        let dt = max(0.001, timestamp - (lastRateTime == 0 ? timestamp : lastRateTime))
        lastRateTime = timestamp
        let slope = (omega - prev) / dt
        slopeSmoothed += (slope - slopeSmoothed) * (1 - exp(-dt / 0.12))
        var lead = slopeSmoothed * 0.06
        if lead > 0.6 { lead = 0.6 } else if lead < -0.6 { lead = -0.6 }
        lead *= min(1.0, abs(omega) / 0.35)
        var predicted = omega + lead
        if omega >= 0 { if predicted < 0 { predicted = 0 } }
        else { if predicted > 0 { predicted = 0 } }

        updateRate(now: timestamp, predicted: predicted)
        onUpdate?(omega)
    }

    // MARK: - 倍速状态机

    private func updateRate(now: TimeInterval, predicted: Double) {
        // 目标和安卓一样：先按预测角度算倍速，再用状态机决定能不能真的走
        let rpm = abs(predicted) * 60.0 / (2 * Double.pi)
        let ar = min(GyroDriver.maxRate, rpm / max(1.0, baseRPM))

        // 急停刹车保护：正放中猛减速，0.9 秒内不许倒放（挡掉手回弹的负向尾巴）
        if omega > 0 && slopeSmoothed <= BRAKE_SLOPE {
            brakeUntil = now + BRAKE_HOLD
        }
        if now < brakeUntil && predicted < 0 && ar < BRAKE_ALLOW_RATE {
            rate = 0
            playDir = 0
            reverseSince = nil
            revPeak = 0
        }

        // 静止地板：0.04 rad/s 以下当作没动
        if abs(omega) < STILL_OMEGA {
            rate = 0
            playDir = 0
            reverseSince = nil
            revPeak = 0
            return
        }

        let want = ar < DEAD_RATE ? 0 : (predicted >= 0 ? 1 : -1)
        if want == 0 {
            rate = 0
            playDir = 0
            reverseSince = nil
            revPeak = 0
            return
        }

        if playDir != 0 && want != playDir {
            // 想换向（尤其从静止直接逆时针倒放）：持续 0.4s + 幅度够大 + 仍在峰值附近
            if reverseSince == nil {
                reverseSince = now
                revPeak = ar
            }
            if ar > revPeak { revPeak = ar }
            let sustained = ar >= REVERSE_MIN_RATE
                && (now - (reverseSince ?? now)) >= REVERSE_HOLD
                && ar >= revPeak * 0.95
            if sustained {
                playDir = want
                reverseSince = nil
                revPeak = 0
                rate = Double(want) * ar
            } else {
                rate = 0
            }
        } else {
            reverseSince = nil
            revPeak = 0
            if playDir == 0 {
                // 关键：从静止起步时，顺时针/逆时针都只要够 START_RATE 就动，
                // 不再强制逆时针等 0.4 秒（之前逆时针要等，所以"逆时针不正常"）
                if ar < START_RATE {
                    rate = 0
                } else {
                    playDir = want
                    rate = Double(want) * ar
                }
            } else {
                playDir = want
                if ar < STOP_RATE {
                    rate = 0
                    playDir = 0
                } else {
                    rate = Double(want) * ar
                }
            }
        }
    }

    func getRate() -> Double { rate }

    // MARK: - 校准

    func startCalibration() {
        calibrating = true
        calSamples.removeAll()
        calStart = 0
        calFailCount = 0
    }

    func finishTempCalibration() {
        calibrating = false
    }

    private func finishCalibration(ok: Bool) {
        calibrating = false
        if ok {
            let mean = calSamples.reduce(0, +) / Double(max(1, calSamples.count))
            bias = mean
            biasValid = true
            calFailCount = 0
            onCalibrationDone?(true, bias)
        } else {
            calFailCount += 1
            onCalibrationDone?(false, bias)
        }
        calSamples.removeAll()
    }

    /// 静止判定：连续 0.6 秒 ω 都很小
    var isStill: Bool { abs(omega) < STILL_OMEGA }
}
