import UIKit
import WebKit
import AudioToolbox
import AVFoundation

/// Окно с интерфейсом (тот же index.html, что и в Android-версии) и мост window.Android -> Swift.
final class WebViewController: UIViewController, WKScriptMessageHandler {
    private var web: WKWebView!
    private let poller = Poller()
    private let bg = UIColor(red: 0.047, green: 0.055, blue: 0.067, alpha: 1)

    /// JS-прослойка: страница вызывает window.Android.* так же, как в Android-версии.
    private static func shim(_ ver: String) -> String {
        return """
        (function(){
          var post=function(m,a){try{window.webkit.messageHandlers.native.postMessage({m:m,a:a||[]});}catch(e){}};
          window.Android={
            start:function(ip,port,unit){post('start',[ip,port,unit]);},
            stop:function(){post('stop');},
            setMode:function(m){post('setMode',[m]);},
            gateway:function(){return '';},
            keepAwake:function(on){post('keepAwake',[!!on]);},
            vibrate:function(ms){post('vibrate',[ms]);},
            saveFile:function(n,mime,t){post('saveFile',[n,mime,t]);return 'меню «Поделиться»';},
            exit:function(){},
            copyText:function(t){post('copyText',[t]);},
            version:function(){return '\(ver)';},
            checkUpdate:function(silent){ if(!silent){ setTimeout(function(){ if(window.onUpdate) window.onUpdate({state:'error',msg:'На iPhone обновление ставится вручную: скачай новый ScannerOBD1.ipa из Releases (ios-latest) и поставь через Sideloadly или AltStore.'}); },50); } },
            installUpdate:function(){},
            setOrientation:function(m){post('setOrientation',[m]);}
          };
          document.addEventListener('DOMContentLoaded',function(){
            var s=document.createElement('style');
            s.textContent='input,select,textarea{font-size:16px!important}';
            document.head.appendChild(s);
          });
        })();
        """
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = bg
        // голосовые предупреждения должны звучать и при включённом беззвучном режиме, приглушая музыку
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .spokenAudio, options: [.duckOthers])
        let ver = (Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String) ?? "1.0"
        let uc = WKUserContentController()
        uc.add(self, name: "native")
        uc.addUserScript(WKUserScript(source: WebViewController.shim(ver), injectionTime: .atDocumentStart, forMainFrameOnly: true))
        let cfg = WKWebViewConfiguration()
        cfg.userContentController = uc
        web = WKWebView(frame: view.bounds, configuration: cfg)
        web.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        web.isOpaque = false
        web.backgroundColor = bg
        web.scrollView.backgroundColor = bg
        web.scrollView.contentInsetAdjustmentBehavior = .never
        web.scrollView.bounces = false
        web.scrollView.minimumZoomScale = 1
        web.scrollView.maximumZoomScale = 1
        view.addSubview(web)

        poller.onPush = { [weak self] json in
            DispatchQueue.main.async {
                self?.web.evaluateJavaScript("window.onBridgeData&&window.onBridgeData(\(json))", completionHandler: nil)
            }
        }
        if let url = Bundle.main.url(forResource: "index", withExtension: "html"),
           let html = try? String(contentsOf: url, encoding: .utf8) {
            // https-адрес нужен, чтобы localStorage (настройки, история) сохранялся между запусками
            web.loadHTMLString(html, baseURL: URL(string: "https://obd1.app/"))
        }
        NotificationCenter.default.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { [weak self] _ in
            self?.poller.visible = true
        }
        NotificationCenter.default.addObserver(forName: UIApplication.willResignActiveNotification, object: nil, queue: .main) { [weak self] _ in
            self?.poller.visible = false
        }
    }

    override var supportedInterfaceOrientations: UIInterfaceOrientationMask { return AppDelegate.mask }
    override var shouldAutorotate: Bool { return true }
    override var preferredStatusBarStyle: UIStatusBarStyle { return .lightContent }
    override var prefersHomeIndicatorAutoHidden: Bool { return true }

    // ---- мост
    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard let body = message.body as? [String: Any], let m = body["m"] as? String else { return }
        let a = (body["a"] as? [Any]) ?? []
        func s(_ i: Int) -> String {
            if i >= a.count { return "" }
            if let x = a[i] as? String { return x }
            return "\(a[i])"
        }
        func n(_ i: Int) -> Int {
            if i >= a.count { return 0 }
            if let x = a[i] as? NSNumber { return x.intValue }
            return Int(s(i)) ?? 0
        }
        func b(_ i: Int) -> Bool {
            if i >= a.count { return false }
            if let x = a[i] as? NSNumber { return x.boolValue }
            return false
        }
        switch m {
        case "start": poller.start(ip: s(0), port: n(1) > 0 ? n(1) : 502, unit: n(2))
        case "stop": poller.stop()
        case "setMode": poller.wantMode = n(0)
        case "keepAwake": UIApplication.shared.isIdleTimerDisabled = b(0)
        case "vibrate": AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
        case "copyText": UIPasteboard.general.string = s(0)
        case "saveFile": share(name: s(0), text: s(2))
        case "setOrientation": setOrientation(s(0))
        default: break
        }
    }

    private func share(name: String, text: String) {
        let safe = name.replacingOccurrences(of: "/", with: "_")
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(safe)
        guard let data = text.data(using: .utf8) else { return }
        do { try data.write(to: url) } catch { return }
        let vc = UIActivityViewController(activityItems: [url], applicationActivities: nil)
        vc.popoverPresentationController?.sourceView = view
        vc.popoverPresentationController?.sourceRect = CGRect(x: view.bounds.midX, y: view.bounds.midY, width: 1, height: 1)
        present(vc, animated: true, completion: nil)
    }

    /// mode: auto / system (по датчику), portrait, landscape.
    private func setOrientation(_ mode: String) {
        switch mode {
        case "portrait": AppDelegate.mask = .portrait
        case "landscape": AppDelegate.mask = .landscape
        default: AppDelegate.mask = UIDevice.current.userInterfaceIdiom == .pad ? .all : .allButUpsideDown
        }
        if #available(iOS 16.0, *) {
            setNeedsUpdateOfSupportedInterfaceOrientations()
            if let scene = view.window?.windowScene {
                scene.requestGeometryUpdate(.iOS(interfaceOrientations: AppDelegate.mask)) { _ in }
            }
        } else {
            if mode == "portrait" {
                UIDevice.current.setValue(UIInterfaceOrientation.portrait.rawValue, forKey: "orientation")
            } else if mode == "landscape" {
                UIDevice.current.setValue(UIInterfaceOrientation.landscapeLeft.rawValue, forKey: "orientation")
            }
            UIViewController.attemptRotationToDeviceOrientation()
        }
    }
}
