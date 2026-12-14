//
//  AppDelegate.swift
//  AirVinyl
//

import UIKit
import AVFoundation

@main
final class AppDelegate: UIResponder, UIApplicationDelegate {

    var window: UIWindow?

    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
        let w = UIWindow(frame: UIScreen.main.bounds)
        w.backgroundColor = .black
        w.rootViewController = MainViewController()
        w.makeKeyAndVisible()
        window = w
        // 放歌时不自动锁屏
        application.isIdleTimerDisabled = true

        // 允许 App 在静音键打开时也能出声（DJ 场景必须）。
        // 注意：不能在启动时就 setActive，真机上会返回 -50，随后 AVAudioEngine
        // 拿不到 outputNode 会抛 NSException 直接闪退。激活统一交给 AudioEngine。
        do {
            try AVAudioSession.sharedInstance().setCategory(.playback, mode: .default,
                                                            options: [])
        } catch {
            print("audio session category: \(error)")
        }
        return true
    }

    /// 全向支持：防止个别系统版本把根视图锁回竖屏
    func application(_ application: UIApplication,
                     supportedInterfaceOrientationsFor window: UIWindow?) -> UIInterfaceOrientationMask {
        return .all
    }
}
