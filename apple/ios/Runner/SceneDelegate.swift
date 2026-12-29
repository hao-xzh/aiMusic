import Flutter
import UIKit

class SceneDelegate: FlutterSceneDelegate {
  private var hdr: PipoHDR?

  override func sceneDidBecomeActive(_ scene: UIScene) {
    super.sceneDidBecomeActive(scene)
    guard hdr == nil, let windowScene = scene as? UIWindowScene,
          let controller = windowScene.windows.compactMap({ $0.rootViewController as? FlutterViewController }).first else { return }
    hdr = PipoHDR(controller.binaryMessenger, view: controller.view)
  }
}
