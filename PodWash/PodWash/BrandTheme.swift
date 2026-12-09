//
//  BrandTheme.swift
//  PodWash
//
//  Slice 21 — Semantic brand tokens (ADR-019). Dark appearance only.
//

import SwiftUI

/// Semantic brand tokens — dark appearance only (Slice 21 / ADR-019).
enum BrandTheme {
    /// Home-screen + in-app wordmark label; must equal `CFBundleDisplayName`.
    static let approvedDisplayName: String = "PodWash"

    // MARK: sRGB components (0…1) — test contract AC1 (± 0.001)

    static let primaryRed: Double = 0.443
    static let primaryGreen: Double = 0.718
    static let primaryBlue: Double = 1.000

    static let accentRed: Double = 0.996
    static let accentGreen: Double = 0.604
    static let accentBlue: Double = 0.176

    static let surfaceRed: Double = 0.039
    static let surfaceGreen: Double = 0.047
    static let surfaceBlue: Double = 0.063

    // The primary blue is too light for white text (2.1:1). Use the surface
    // ink so labels on a primary-filled control meet the 4.5:1 text target.
    static let onPrimaryRed: Double = surfaceRed
    static let onPrimaryGreen: Double = surfaceGreen
    static let onPrimaryBlue: Double = surfaceBlue

    static let onSurfaceRed: Double = 0.941
    static let onSurfaceGreen: Double = 0.953
    static let onSurfaceBlue: Double = 0.965

    // MARK: SwiftUI colors (built from the components above)

    static var primary: Color {
        Color(.sRGB, red: primaryRed, green: primaryGreen, blue: primaryBlue, opacity: 1)
    }

    static var accent: Color {
        Color(.sRGB, red: accentRed, green: accentGreen, blue: accentBlue, opacity: 1)
    }

    static var surface: Color {
        Color(.sRGB, red: surfaceRed, green: surfaceGreen, blue: surfaceBlue, opacity: 1)
    }

    static var onPrimary: Color {
        Color(.sRGB, red: onPrimaryRed, green: onPrimaryGreen, blue: onPrimaryBlue, opacity: 1)
    }

    static var onSurface: Color {
        Color(.sRGB, red: onSurfaceRed, green: onSurfaceGreen, blue: onSurfaceBlue, opacity: 1)
    }
}
