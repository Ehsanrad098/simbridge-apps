import Foundation
import UserNotifications
import UIKit

final class NotificationHelper: NSObject, UNUserNotificationCenterDelegate {
    static let shared = NotificationHelper()

    private let categorySms = "SIMBRIDGE_SMS_CATEGORY"
    private let actionReply = "SIMBRIDGE_SMS_REPLY"
    private let actionCopyOtp = "SIMBRIDGE_SMS_COPY_OTP"

    var onQuickReplySms: ((String, String, Int) -> Void)?

    func configure() {
        let center = UNUserNotificationCenter.current()
        center.delegate = self

        let replyAction = UNTextInputNotificationAction(
            identifier: actionReply,
            title: "پاسخ سریع با سیم‌کارت اندروید",
            options: [],
            textInputButtonTitle: "ارسال",
            textInputPlaceholder: "متن پاسخ پیامک..."
        )

        let copyOtpAction = UNNotificationAction(
            identifier: actionCopyOtp,
            title: "کپی رمز پویا / کد تایید",
            options: [.foreground]
        )

        let category = UNNotificationCategory(
            identifier: categorySms,
            actions: [replyAction, copyOtpAction],
            intentIdentifiers: [],
            options: []
        )
        center.setNotificationCategories([category])

        center.requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in }
    }

    func showIncomingSmsNotification(
        senderTitle: String,
        address: String,
        body: String,
        simSlot: Int,
        otp: String?
    ) {
        let content = UNMutableNotificationContent()
        content.title = senderTitle
        if let otp = otp, !otp.isEmpty {
            content.subtitle = "رمز شناسایی‌شده: \(otp)"
        }
        content.body = body
        content.sound = .default
        content.categoryIdentifier = categorySms
        content.userInfo = [
            "address": address,
            "simSlot": simSlot,
            "otp": otp ?? ""
        ]

        let req = UNNotificationRequest(
            identifier: UUID().uuidString,
            content: content,
            trigger: nil
        )
        UNUserNotificationCenter.current().add(req)
    }

    // Show banners even when app is open in foreground
    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        completionHandler([.banner, .sound])
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        let info = response.notification.request.content.userInfo
        let address = info["address"] as? String ?? ""
        let simSlot = info["simSlot"] as? Int ?? 0
        let otp = info["otp"] as? String ?? ""

        if response.actionIdentifier == actionReply,
           let textResp = response as? UNTextInputNotificationResponse,
           !address.isEmpty {
            let replyBody = textResp.userText.trimmingCharacters(in: .whitespacesAndNewlines)
            if !replyBody.isEmpty {
                onQuickReplySms?(address, replyBody, simSlot)
            }
        } else if response.actionIdentifier == actionCopyOtp, !otp.isEmpty {
            UIPasteboard.general.string = otp
        }
        completionHandler()
    }
}
