import SwiftUI
import UIKit

struct MessagesTabView: View {
    @EnvironmentObject var coordinator: BridgeCoordinator
    @State private var showComposeSheet = false
    @State private var copiedOtpBanner: String?

    var body: some View {
        NavigationStack {
            ZStack(alignment: .bottom) {
                List {
                    if coordinator.smsThreads.isEmpty {
                        Section {
                            VStack(spacing: 10) {
                                Image(systemName: "bubble.left.and.bubble.right")
                                    .font(.largeTitle)
                                    .foregroundColor(.gray)
                                Text(coordinator.isAnyTransportConnected ? "هنوز پیامکی دریافت نشده است" : "ابتدا از تب «اتصال» به گوشی اندروید متصل شوید")
                                    .font(.subheadline)
                                    .foregroundColor(.secondary)
                                    .multilineTextAlignment(.center)
                            }
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 32)
                        }
                    } else {
                        ForEach(coordinator.smsThreads) { thread in
                            NavigationLink {
                                ThreadChatView(
                                    threadId: thread.threadId,
                                    address: thread.address,
                                    displayTitle: thread.displayTitle
                                )
                            } label: {
                                VStack(alignment: .leading, spacing: 6) {
                                    HStack {
                                        Text(thread.displayTitle)
                                            .font(.headline)
                                        if thread.unread {
                                            Circle()
                                                .fill(Color.cyan)
                                                .frame(width: 8, height: 8)
                                        }
                                        Spacer()
                                        Text(formatTime(thread.timestamp))
                                            .font(.caption)
                                            .foregroundColor(.secondary)
                                    }

                                    Text(thread.lastBody)
                                        .font(.subheadline)
                                        .foregroundColor(.secondary)
                                        .lineLimit(2)

                                    if let otp = thread.otp, !otp.isEmpty {
                                        Button {
                                            UIPasteboard.general.string = otp
                                            copiedOtpBanner = otp
                                            DispatchQueue.main.asyncAfter(deadline: .now() + 2) {
                                                copiedOtpBanner = nil
                                            }
                                        } label: {
                                            HStack(spacing: 4) {
                                                Image(systemName: "doc.on.doc.fill")
                                                Text("کپی رمز پویا: \(otp)")
                                            }
                                            .font(.caption.bold())
                                            .padding(.horizontal, 10)
                                            .padding(.vertical, 5)
                                            .background(Color.cyan.opacity(0.18))
                                            .foregroundColor(.cyan)
                                            .clipShape(Capsule())
                                        }
                                        .buttonStyle(.borderless)
                                    }
                                }
                                .padding(.vertical, 4)
                            }
                        }
                    }
                }
                .refreshable {
                    coordinator.requestFullSync()
                }

                if let otp = copiedOtpBanner {
                    Text("رمز \(otp) در کلیپ‌بورد آیفون کپی شد")
                        .font(.footnote.bold())
                        .padding(.horizontal, 16)
                        .padding(.vertical, 10)
                        .background(Color.green)
                        .foregroundColor(.white)
                        .clipShape(Capsule())
                        .padding(.bottom, 16)
                }
            }
            .navigationTitle("پیامک‌ها")
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    Button {
                        showComposeSheet = true
                    } label: {
                        Image(systemName: "square.and.pencil")
                    }
                }
                ToolbarItem(placement: .navigationBarTrailing) {
                    SimSlotPicker()
                }
            }
            .sheet(isPresented: $showComposeSheet) {
                ComposeSmsSheet()
                    .environmentObject(coordinator)
                    .environment(\.layoutDirection, .rightToLeft)
            }
        }
    }

    private func formatTime(_ ms: TimeInterval) -> String {
        guard ms > 0 else { return "" }
        let date = Date(timeIntervalSince1970: ms / 1000.0)
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "fa_IR")
        formatter.dateFormat = Calendar.current.isDateInToday(date) ? "HH:mm" : "MM/dd"
        return formatter.string(from: date)
    }
}

struct ThreadChatView: View {
    @EnvironmentObject var coordinator: BridgeCoordinator
    let threadId: String
    let address: String
    let displayTitle: String

    @State private var draftText: String = ""

    var body: some View {
        VStack(spacing: 0) {
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(spacing: 10) {
                        ForEach(coordinator.currentThreadMessages) { msg in
                            HStack {
                                if msg.outgoing { Spacer(minLength: 45) }
                                VStack(alignment: .leading, spacing: 6) {
                                    Text(msg.body)
                                        .font(.body)
                                        .foregroundColor(.white)

                                    if let otp = msg.otp, !otp.isEmpty {
                                        Button {
                                            UIPasteboard.general.string = otp
                                        } label: {
                                            Label("کپی کد: \(otp)", systemImage: "doc.on.doc")
                                                .font(.caption.bold())
                                                .padding(.horizontal, 8)
                                                .padding(.vertical, 4)
                                                .background(Color.black.opacity(0.28))
                                                .foregroundColor(.cyan)
                                                .clipShape(Capsule())
                                        }
                                    }
                                }
                                .padding(12)
                                .background(msg.outgoing ? Color.blue : Color(white: 0.18))
                                .clipShape(RoundedRectangle(cornerRadius: 16))
                                if !msg.outgoing { Spacer(minLength: 45) }
                            }
                            .id(msg.id)
                        }
                    }
                    .padding(14)
                }
                .onChange(of: coordinator.currentThreadMessages.count) { _ in
                    if let last = coordinator.currentThreadMessages.last {
                        withAnimation { proxy.scrollTo(last.id, anchor: .bottom) }
                    }
                }
            }

            Divider()

            HStack(spacing: 10) {
                TextField("متن پاسخ پیامک...", text: $draftText, axis: .vertical)
                    .textFieldStyle(.roundedBorder)
                    .lineLimit(1...4)

                Button {
                    let text = draftText
                    draftText = ""
                    coordinator.sendSms(to: address, body: text)
                } label: {
                    Image(systemName: "arrow.up.circle.fill")
                        .font(.system(size: 32))
                        .foregroundColor(draftText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? .gray : .cyan)
                }
                .disabled(draftText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
            .padding(12)
            .background(Color(white: 0.08))
        }
        .navigationTitle(displayTitle)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button {
                    coordinator.dial(number: address)
                } label: {
                    Image(systemName: "phone.fill")
                }
            }
        }
        .onAppear {
            coordinator.loadThreadMessages(threadId: threadId, address: address)
        }
    }
}

struct ComposeSmsSheet: View {
    @EnvironmentObject var coordinator: BridgeCoordinator
    @Environment(\.dismiss) private var dismiss

    @State private var recipient: String = ""
    @State private var messageBody: String = ""

    var body: some View {
        NavigationStack {
            Form {
                Section("گیرنده") {
                    TextField("شماره موبایل (مثلاً 0912...)", text: $recipient)
                        .keyboardType(.phonePad)
                        .environment(\.layoutDirection, .leftToRight)
                }

                Section("انتخاب سیم‌کارت ارسال") {
                    Picker("سیم‌کارت", selection: $coordinator.selectedSimSlot) {
                        ForEach(coordinator.sims) { sim in
                            Text("\(sim.carrier) (سیم \(sim.slot + 1))").tag(sim.slot)
                        }
                    }
                }

                Section("متن پیامک") {
                    TextEditor(text: $messageBody)
                        .frame(minHeight: 120)
                }
            }
            .navigationTitle("پیامک جدید")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("انصراف") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("ارسال") {
                        coordinator.sendSms(to: recipient, body: messageBody)
                        dismiss()
                    }
                    .disabled(recipient.isEmpty || messageBody.isEmpty)
                }
            }
        }
    }
}

struct SimSlotPicker: View {
    @EnvironmentObject var coordinator: BridgeCoordinator

    var body: some View {
        if coordinator.sims.count > 1 {
            Menu {
                ForEach(coordinator.sims) { sim in
                    Button {
                        coordinator.selectedSimSlot = sim.slot
                    } label: {
                        Label(
                            "\(sim.carrier) (سیم \(sim.slot + 1))",
                            systemImage: coordinator.selectedSimSlot == sim.slot ? "checkmark.circle.fill" : "simcard"
                        )
                    }
                }
            } label: {
                Label("سیم \(coordinator.selectedSimSlot + 1)", systemImage: "simcard.2")
                    .font(.caption.bold())
            }
        }
    }
}
