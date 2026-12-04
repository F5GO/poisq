import SwiftUI

/// Громкость колонки Music Assistant поверх обложки, у правого края — по образцу системной громкости iOS.
/// В покое — узкая полоска; при касании она плавно раскрывается в широкую плашку,
/// а через секунду после отпускания сворачивается. Тянуть можно с любого места: громкость меняется
/// относительно начала касания, как у системной плашки.
/// Свой жест, потому что у системы нет вертикального ползунка с таким поведением.
struct CastVolumePill: View {
    /// Громкость колонки 0…100.
    let volume: Int
    let height: CGFloat
    let onChange: (Int) -> Void

    @State private var value: Double = 0
    @State private var expanded = false
    @State private var dragStart: Double?
    @State private var collapse: Task<Void, Never>?

    private var collapsedHeight: CGFloat { height * 0.6 }
    private var size: CGSize { expanded ? CGSize(width: 56, height: height) : CGSize(width: 16, height: collapsedHeight) }
    private var atEdge: Bool { value <= 0 || value >= 100 }

    var body: some View {
        pill
            // Зона касания шире и выше самой полоски: так в неё легко попасть пальцем, не целясь.
            .frame(width: expanded ? 72 : 60, height: expanded ? height : collapsedHeight + 44, alignment: .trailing)
            .contentShape(.rect)
            // Важнее прокрутки плеера: иначе движение по полоске сворачивает плеер вместо смены громкости.
            .highPriorityGesture(drag)
            .sensoryFeedback(trigger: atEdge) { _, edge in edge && dragStart != nil ? .impact(weight: .light) : nil }
            .onAppear { value = Double(volume) }
            // Громкость, пришедшая с колонки, меняется плавно, а не скачком; во время касания главный — палец.
            .onChange(of: volume) { _, new in if dragStart == nil { withAnimation(.smooth) { value = Double(new) } } }
            .onDisappear { collapse?.cancel() }
            .accessibilityElement()
            .accessibilityLabel("Speaker Volume")
            .accessibilityValue(Text(value / 100, format: .percent.precision(.fractionLength(0))))
            .accessibilityAdjustableAction { direction in
                switch direction {
                case .increment: set(value + 5)
                case .decrement: set(value - 5)
                @unknown default: break
                }
            }
    }

    private var pill: some View {
        Color.clear
            .overlay {
                // Белое заполнение, как у системной плашки громкости. Доля от фактической высоты плашки через масштаб,
                // а не своя высота: при раскрытии и сворачивании заливка всегда идёт ровно вместе с плашкой.
                Rectangle()
                    .fill(.white)
                    .scaleEffect(x: 1, y: value / 100, anchor: .bottom)
            }
            .overlay(alignment: .bottom) {
                if expanded {
                    Image(systemName: "speaker.wave.3.fill", variableValue: value / 100)
                        .font(.body.weight(.semibold))
                        .foregroundStyle(.gray)
                        .padding(.bottom, 16)
                        .transition(.blurReplace)
                }
            }
            .frame(width: size.width, height: size.height)
            // Системный материал, а не glassEffect: стекло анимирует свою форму отдельно от содержимого,
            // и при раскрытии и сворачивании белая заливка вылезала за его край и теряла скругление.
            // Материал — обычный слой той же раскладки: плашка и заливка меняют форму одним кадром.
            .background(.ultraThinMaterial)
            .clipShape(.capsule)
    }

    private var drag: some Gesture {
        // В координатах экрана: плашка растёт прямо под пальцем, и в своих координатах смещение искажалось бы.
        DragGesture(minimumDistance: 0, coordinateSpace: .global)
            .onChanged { g in
                if dragStart == nil {
                    dragStart = value
                    collapse?.cancel()
                    withAnimation(.bouncy) { expanded = true }
                }
                set((dragStart ?? value) - g.translation.height / height * 100)
            }
            .onEnded { _ in
                dragStart = nil
                collapse?.cancel()
                // Задержки сворачивания у системы нет в API: 1,2 с — примерно как у системной плашки громкости.
                collapse = Task {
                    try? await Task.sleep(for: .seconds(1.2))
                    guard !Task.isCancelled else { return }
                    withAnimation(.smooth) { expanded = false }
                }
            }
    }

    private func set(_ new: Double) {
        let clamped = min(max(new, 0), 100)
        let changed = Int(clamped.rounded()) != Int(value.rounded())
        value = clamped
        if changed { onChange(Int(clamped.rounded())) }
    }
}

#Preview {
    @Previewable @State var volume = 40
    ZStack(alignment: .trailing) {
        RoundedRectangle(cornerRadius: 24).fill(.brown).frame(width: 340, height: 340)
        CastVolumePill(volume: volume, height: 200) { volume = $0 }.padding(.trailing, 20)
    }
}
