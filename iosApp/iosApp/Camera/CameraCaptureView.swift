//
//  CameraCaptureView.swift
//  Caretta Friends — native iOS camera (iOS 16+, device-only)
//
//  Presented from the native SwiftUI shell when the user taps "+".
//  Flow: live preview / recent-photos strip / full gallery -> capture or pick
//        -> burn overlay (author + date) + write EXIF/GPS metadata into the LOCAL file
//        -> onDone(imagePath, lat, lng, taken, sourceId).
//
//  Frameworks: SwiftUI, AVFoundation, Photos, PhotosUI, CoreLocation,
//              ImageIO, UniformTypeIdentifiers, UIKit (all system, no deps).
//
//  NOTE: The camera does NOT work in the iOS Simulator (device-only). The view
//  degrades to a "camera unavailable" state; the gallery strip still works.
//

import SwiftUI
import AVFoundation
import Photos
import PhotosUI
import CoreLocation
import ImageIO
import UniformTypeIdentifiers
import UIKit
import ComposeApp

// MARK: - Public entry point

/// Full-screen native camera. Hand the result back via `onDone(imagePath, lat, lng, taken, sourceId)`.
/// `imagePath` is an absolute file path (JPEG in the app's Documents dir) with the
/// overlay burned in AND GPS/timestamp written into EXIF — that EXIF stays on this phone, since
/// uploads are stripped of metadata (`stripImageMetadata`). `lat`/`lng` and `taken` are nil when
/// nobody knows where or when the picture was taken: see `PhotoOrigin`.
///
/// `sourceId` is the Photos asset the image came from, or nil for a live capture. The app uses it
/// to notice the same photo being imported twice — the file can't serve for that, since every
/// import is re-encoded here with a fresh overlay and so has different bytes.
struct CameraCaptureView: View {

    let author: String
    let onDone: (_ imagePath: String, _ lat: Double?, _ lng: Double?, _ taken: Date?, _ sourceId: String?) -> Void
    let onCancel: () -> Void

    @StateObject private var camera = CameraController()
    @StateObject private var location = LocationProvider()
    @StateObject private var recents = RecentPhotosProvider()

    @State private var pickerItem: PhotosPickerItem?
    @State private var isProcessing = false

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            if camera.isConfigured {
                CameraPreview(session: camera.session, isConfigured: camera.isConfigured)
                    .ignoresSafeArea()
            } else {
                unavailableState
            }

            VStack(spacing: 0) {
                topBar
                Spacer()
                bottomBar
            }
            .padding(.vertical, 8)

            if isProcessing {
                Color.black.opacity(0.55).ignoresSafeArea()
                ProgressView().tint(.white).scaleEffect(1.4)
            }
        }
        .preferredColorScheme(.dark)
        .onAppear {
            camera.onPhoto = { image in placeAndProcess(image, taken: Date()) }
            camera.start()
            location.start()
            recents.load()
        }
        .onDisappear { camera.stop() }
        .onChange(of: pickerItem) { item in loadFromPicker(item) }
    }

    // MARK: Sub-views

    private var topBar: some View {
        HStack {
            Button(action: onCancel) {
                Image(systemName: "xmark")
                    .font(.title3.weight(.semibold))
                    .foregroundColor(.white)
                    .padding(12)
                    .background(.ultraThinMaterial, in: Circle())
            }
            Spacer()
            Button { camera.toggleFlash() } label: {
                Image(systemName: camera.flashMode == .on ? "bolt.fill" : "bolt.slash.fill")
                    .font(.title3.weight(.semibold))
                    .foregroundColor(.white)
                    .padding(12)
                    .background(.ultraThinMaterial, in: Circle())
            }
        }
        .padding(.horizontal)
    }

    private var bottomBar: some View {
        VStack(spacing: 14) {
            galleryStrip
            HStack {
                // Full gallery (system picker)
                PhotosPicker(selection: $pickerItem, matching: .images, photoLibrary: .shared()) {
                    Image(systemName: "photo.on.rectangle.angled")
                        .font(.title2)
                        .foregroundColor(.white)
                        .frame(width: 52, height: 52)
                        .background(.ultraThinMaterial, in: Circle())
                }
                Spacer()
                // Shutter
                Button { camera.capture() } label: {
                    ZStack {
                        Circle().strokeBorder(.white, lineWidth: 4).frame(width: 74, height: 74)
                        Circle().fill(.white).frame(width: 60, height: 60)
                    }
                }
                .disabled(!camera.isConfigured || isProcessing)
                .opacity(camera.isConfigured ? 1 : 0.4)
                Spacer()
                Color.clear.frame(width: 52, height: 52) // symmetry spacer
            }
            .padding(.horizontal, 24)
        }
    }

    private var galleryStrip: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(recents.assets, id: \.localIdentifier) { asset in
                    RecentThumbnail(asset: asset, provider: recents)
                        .onTapGesture { pickRecent(asset) }
                }
            }
            .padding(.horizontal, 16)
        }
        .frame(height: 72)
    }

    private var unavailableState: some View {
        VStack(spacing: 12) {
            Image(systemName: "camera.fill").font(.system(size: 44)).foregroundColor(.white.opacity(0.6))
            Text(camera.statusMessage)
                .multilineTextAlignment(.center)
                .foregroundColor(.white.opacity(0.8))
                .padding(.horizontal, 40)
            if camera.permissionDenied {
                Button(IosEntryKt.currentStrings().openSettings) {
                    if let url = URL(string: UIApplication.openSettingsURLString) {
                        UIApplication.shared.open(url)
                    }
                }
                .buttonStyle(.borderedProminent)
            }
        }
    }

    // MARK: Result handling

    private func pickRecent(_ asset: PHAsset) {
        recents.original(of: asset) { data in
            guard let data, let image = UIImage(data: data) else { return }
            process(image, origin: PhotoOrigin(imported: data, asset: asset), sourceId: asset.localIdentifier)
        }
    }

    private func loadFromPicker(_ item: PhotosPickerItem?) {
        guard let item else { return }
        Task {
            guard
                let data = try? await item.loadTransferable(type: Data.self),
                let image = UIImage(data: data)
            else { return }
            await MainActor.run {
                process(image, origin: PhotoOrigin(imported: data), sourceId: item.itemIdentifier)
            }
        }
    }

    /// A live shot: give the phone a few seconds to find out where it is, if it doesn't know yet.
    private func placeAndProcess(_ image: UIImage, taken: Date) {
        guard !isProcessing else { return }
        isProcessing = true
        Task { @MainActor in
            let place = await location.fix(at: taken)
            isProcessing = false
            process(image, origin: PhotoOrigin(location: place, date: taken), sourceId: nil)
        }
    }

    /// Burn overlay + write metadata off the main thread, then fire `onDone`.
    private func process(_ image: UIImage, origin: PhotoOrigin, sourceId: String?) {
        guard !isProcessing else { return }
        isProcessing = true
        let author = self.author
        let loc = origin.location
        let date = origin.date
        DispatchQueue.global(qos: .userInitiated).async {
            let lines = OverlayFormatter.lines(author: author, date: date)
            let burned = ImageMetadataWriter.burn(lines: lines, on: image)
            let url = ImageMetadataWriter.writeJPEG(burned, location: loc, author: author, date: date)
            // Durability: also save the finished photo to the user's Photos, in a "Caretta Friends"
            // album — so nest photos survive an app reinstall and are theirs to keep (like FaceAlarm).
            if let url { PhotoAlbumSaver.save(fileURL: url) }
            DispatchQueue.main.async {
                isProcessing = false
                if let url {
                    onDone(url.path, loc?.coordinate.latitude, loc?.coordinate.longitude, date, sourceId)
                }
            }
        }
    }
}

// MARK: - Where and when

/// What is known about where and when a picture was taken.
///
/// For a live shot that is the phone's position and the time now. For an import it is only what the
/// picture itself says: yesterday's photo of another beach must not become today's nest on this one,
/// so what is missing stays unknown.
struct PhotoOrigin {
    let location: CLLocation?
    let date: Date?

    init(location: CLLocation?, date: Date?) {
        self.location = location
        self.date = date
    }

    init(imported original: Data, asset: PHAsset? = nil) {
        let facts = IosEntryKt.photoFacts(original: original)
        let taken = facts.takenMillis > 0 ? Date(timeIntervalSince1970: Double(facts.takenMillis) / 1000) : nil
        date = taken
        // The library may know the place of a photo whose file doesn't. Its date is no help: for a
        // picture saved from a chat that is the day it was saved.
        location = facts.hasLocation
            ? CLLocation(coordinate: CLLocationCoordinate2D(latitude: facts.lat, longitude: facts.lng),
                         altitude: 0, horizontalAccuracy: -1, verticalAccuracy: -1,
                         timestamp: taken ?? .distantPast)
            : asset?.location
    }
}

// MARK: - Camera controller (AVFoundation)

final class CameraController: NSObject, ObservableObject, AVCapturePhotoCaptureDelegate {

    let session = AVCaptureSession()
    private let sessionQueue = DispatchQueue(label: "camera.session.queue")
    private let photoOutput = AVCapturePhotoOutput()

    @Published var isConfigured = false
    @Published var permissionDenied = false
    @Published var statusMessage = IosEntryKt.currentStrings().cameraStarting
    @Published var flashMode: AVCaptureDevice.FlashMode = .auto

    /// Delivered on the main thread.
    var onPhoto: ((UIImage) -> Void)?

    func start() {
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            configure()
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { [weak self] granted in
                if granted { self?.configure() }
                else { self?.fail(IosEntryKt.currentStrings().cameraDenied, denied: true) }
            }
        default:
            fail(IosEntryKt.currentStrings().cameraDenied, denied: true)
        }
    }

    func stop() {
        sessionQueue.async { [weak self] in
            guard let self, self.session.isRunning else { return }
            self.session.stopRunning()
        }
    }

    func toggleFlash() {
        switch flashMode {
        case .auto: flashMode = .on
        case .on:   flashMode = .off
        default:    flashMode = .auto
        }
    }

    func capture() {
        sessionQueue.async { [weak self] in
            guard let self, self.session.isRunning else { return }
            let settings = AVCapturePhotoSettings()
            if self.photoOutput.supportedFlashModes.contains(self.flashMode) {
                settings.flashMode = self.flashMode
            }
            if let connection = self.photoOutput.connection(with: .video) {
                self.applyPortrait(to: connection)
            }
            self.photoOutput.capturePhoto(with: settings, delegate: self)
        }
    }

    // MARK: - Private

    private func configure() {
        sessionQueue.async { [weak self] in
            guard let self else { return }
            self.session.beginConfiguration()
            self.session.sessionPreset = .photo

            guard
                let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back),
                let input = try? AVCaptureDeviceInput(device: device),
                self.session.canAddInput(input)
            else {
                self.session.commitConfiguration()
                self.fail("Camera unavailable (not supported in the Simulator).", denied: false)
                return
            }
            self.session.addInput(input)

            guard self.session.canAddOutput(self.photoOutput) else {
                self.session.commitConfiguration()
                self.fail("Could not attach the photo output.", denied: false)
                return
            }
            self.session.addOutput(self.photoOutput)
            self.session.commitConfiguration()
            self.session.startRunning()

            DispatchQueue.main.async { self.isConfigured = true }
        }
    }

    private func applyPortrait(to connection: AVCaptureConnection) {
        if #available(iOS 17.0, *) {
            if connection.isVideoRotationAngleSupported(90) { connection.videoRotationAngle = 90 }
        } else if connection.isVideoOrientationSupported {
            connection.videoOrientation = .portrait
        }
    }

    private func fail(_ message: String, denied: Bool) {
        DispatchQueue.main.async {
            self.statusMessage = message
            self.permissionDenied = denied
            self.isConfigured = false
        }
    }

    // AVCapturePhotoCaptureDelegate — called on a private queue.
    func photoOutput(_ output: AVCapturePhotoOutput,
                     didFinishProcessingPhoto photo: AVCapturePhoto,
                     error: Error?) {
        guard error == nil,
              let data = photo.fileDataRepresentation(),
              let image = UIImage(data: data)
        else { return }
        DispatchQueue.main.async { self.onPhoto?(image) }
    }
}

// MARK: - Camera preview (AVCaptureVideoPreviewLayer)

struct CameraPreview: UIViewRepresentable {
    let session: AVCaptureSession
    let isConfigured: Bool // change forces updateUIView so we can set orientation once the connection exists

    func makeUIView(context: Context) -> PreviewView {
        let view = PreviewView()
        view.videoPreviewLayer.session = session
        view.videoPreviewLayer.videoGravity = .resizeAspectFill
        return view
    }

    func updateUIView(_ uiView: PreviewView, context: Context) {
        guard let connection = uiView.videoPreviewLayer.connection else { return }
        if #available(iOS 17.0, *) {
            if connection.isVideoRotationAngleSupported(90) { connection.videoRotationAngle = 90 }
        } else if connection.isVideoOrientationSupported {
            connection.videoOrientation = .portrait
        }
    }

    final class PreviewView: UIView {
        override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
        var videoPreviewLayer: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }
    }
}

// MARK: - Location

final class LocationProvider: NSObject, ObservableObject, CLLocationManagerDelegate {
    private let manager = CLLocationManager()
    @Published var current: CLLocation?

    override init() {
        super.init()
        manager.delegate = self
        manager.desiredAccuracy = kCLLocationAccuracyBest
    }

    func start() { manager.requestWhenInUseAuthorization() }

    /// Where the phone was at `moment`, or nil if nothing trustworthy comes within five seconds.
    @MainActor
    func fix(at moment: Date) async -> CLLocation? {
        let canImprove = [.authorizedWhenInUse, .authorizedAlways].contains(manager.authorizationStatus)
            && manager.accuracyAuthorization == .fullAccuracy
        for attempt in 0...20 {
            if attempt > 0 {
                guard canImprove else { break }
                try? await Task.sleep(nanoseconds: 250_000_000)
            }
            if let here = current {
                let age = Int64(abs(moment.timeIntervalSince(here.timestamp)) * 1000)
                if IosEntryKt.usableFix(ageMillis: age, accuracyM: here.horizontalAccuracy) { return here }
            }
        }
        return nil
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        switch manager.authorizationStatus {
        case .authorizedWhenInUse, .authorizedAlways:
            manager.startUpdatingLocation()
        default:
            break
        }
    }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        if let last = locations.last { current = last }
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) { /* keep last known */ }
}

// MARK: - Recent photos (gallery strip)

final class RecentPhotosProvider: NSObject, ObservableObject {
    @Published var assets: [PHAsset] = []
    private let imageManager = PHCachingImageManager()

    func load() {
        PHPhotoLibrary.requestAuthorization(for: .readWrite) { [weak self] status in
            guard status == .authorized || status == .limited else { return }
            let options = PHFetchOptions()
            options.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
            options.fetchLimit = 30
            let result = PHAsset.fetchAssets(with: .image, options: options)
            var fetched: [PHAsset] = []
            result.enumerateObjects { asset, _, _ in fetched.append(asset) }
            DispatchQueue.main.async { self?.assets = fetched }
        }
    }

    func thumbnail(for asset: PHAsset, size: CGSize, completion: @escaping (UIImage?) -> Void) {
        let options = PHImageRequestOptions()
        options.deliveryMode = .opportunistic
        options.resizeMode = .fast
        options.isNetworkAccessAllowed = true
        imageManager.requestImage(for: asset,
                                  targetSize: size,
                                  contentMode: .aspectFill,
                                  options: options) { image, _ in completion(image) }
    }

    /// The photo's file as the library has it, with the metadata still in it.
    func original(of asset: PHAsset, completion: @escaping (Data?) -> Void) {
        let options = PHImageRequestOptions()
        options.deliveryMode = .highQualityFormat
        options.isNetworkAccessAllowed = true
        imageManager.requestImageDataAndOrientation(for: asset, options: options) { data, _, _, _ in
            DispatchQueue.main.async { completion(data) }
        }
    }
}

struct RecentThumbnail: View {
    let asset: PHAsset
    let provider: RecentPhotosProvider
    @State private var image: UIImage?

    var body: some View {
        ZStack {
            if let image {
                Image(uiImage: image).resizable().scaledToFill()
            } else {
                Color.white.opacity(0.12)
            }
        }
        .frame(width: 60, height: 60)
        .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
        .onAppear {
            provider.thumbnail(for: asset, size: CGSize(width: 120, height: 120)) { image = $0 }
        }
    }
}

// MARK: - Overlay text formatting

enum OverlayFormatter {
    /// Author and time (if it is known) only — deliberately NOT the coordinate.
    ///
    /// The nest's position lives on its record, where the app's access rules cover it. Burned into
    /// the pixels it would survive every crop, forward and export: a photo of a protected nesting
    /// beach that carries its own map. The excavation report prints the coordinate from the record
    /// (`excReportCoord`), so the evidence value is kept where it belongs.
    static func lines(author: String, date: Date?) -> [String] {
        ["Caretta Friends • \(author)"] + (date.map { [dateFormatter.string(from: $0)] } ?? [])
    }

    private static let dateFormatter: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "yyyy-MM-dd HH:mm:ss ZZZZZ"
        return f
    }()
}

// MARK: - Overlay burning + EXIF/GPS writing (ImageIO)

enum ImageMetadataWriter {

    /// Draw `lines` as a bottom banner onto the image and return an upright (.up) UIImage.
    static func burn(lines: [String], on image: UIImage) -> UIImage {
        let format = UIGraphicsImageRendererFormat.default()
        format.scale = 1 // work in pixel space; final JPEG has no misleading scale
        let size = CGSize(width: image.size.width * image.scale,
                          height: image.size.height * image.scale)
        let renderer = UIGraphicsImageRenderer(size: size, format: format)

        return renderer.image { ctx in
            image.draw(in: CGRect(origin: .zero, size: size)) // draws upright regardless of source orientation

            let fontSize = max(size.width * 0.028, 20)
            let font = UIFont.systemFont(ofSize: fontSize, weight: .semibold)
            let shadow = NSShadow()
            shadow.shadowColor = UIColor.black.withAlphaComponent(0.85)
            shadow.shadowBlurRadius = fontSize * 0.18
            shadow.shadowOffset = CGSize(width: 0, height: 1)
            let paragraph = NSMutableParagraphStyle()
            paragraph.lineSpacing = fontSize * 0.18
            let attributes: [NSAttributedString.Key: Any] = [
                .font: font,
                .foregroundColor: UIColor.white,
                .paragraphStyle: paragraph,
                .shadow: shadow
            ]

            let padding = fontSize * 0.7
            let maxTextWidth = size.width - padding * 2
            let text = lines.joined(separator: "\n") as NSString
            let bounds = text.boundingRect(
                with: CGSize(width: maxTextWidth, height: .greatestFiniteMagnitude),
                options: [.usesLineFragmentOrigin, .usesFontLeading],
                attributes: attributes, context: nil)

            let bannerHeight = ceil(bounds.height) + padding * 2
            let bannerRect = CGRect(x: 0, y: size.height - bannerHeight, width: size.width, height: bannerHeight)
            UIColor.black.withAlphaComponent(0.38).setFill()
            ctx.cgContext.fill(bannerRect)

            text.draw(with: CGRect(x: padding, y: bannerRect.minY + padding,
                                   width: maxTextWidth, height: ceil(bounds.height)),
                      options: [.usesLineFragmentOrigin, .usesFontLeading],
                      attributes: attributes, context: nil)
        }
    }

    /// Encode as JPEG in Documents with TIFF Artist, and EXIF DateTimeOriginal and GPS as far as known.
    static func writeJPEG(_ image: UIImage, location: CLLocation?, author: String, date: Date?) -> URL? {
        guard let cgImage = image.cgImage else { return nil }

        let dir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        let url = dir.appendingPathComponent("nest_\(UUID().uuidString).jpg")

        guard let destination = CGImageDestinationCreateWithURL(
            url as CFURL, UTType.jpeg.identifier as CFString, 1, nil
        ) else { return nil }

        var tiff: [CFString: Any] = [
            kCGImagePropertyTIFFArtist: author,
            kCGImagePropertyTIFFSoftware: "Caretta Friends"
        ]
        var properties: [CFString: Any] = [kCGImageDestinationLossyCompressionQuality: 0.9]
        if let date {
            let exifDate = exifFormatter.string(from: date)
            tiff[kCGImagePropertyTIFFDateTime] = exifDate
            properties[kCGImagePropertyExifDictionary] = [
                kCGImagePropertyExifDateTimeOriginal: exifDate,
                kCGImagePropertyExifDateTimeDigitized: exifDate
            ] as [CFString: Any]
        }
        properties[kCGImagePropertyTIFFDictionary] = tiff
        if let location {
            properties[kCGImagePropertyGPSDictionary] = gpsDictionary(for: location, timed: date != nil)
        }

        CGImageDestinationAddImage(destination, cgImage, properties as CFDictionary)
        guard CGImageDestinationFinalize(destination) else { return nil }
        return url
    }

    // MARK: Helpers

    private static func gpsDictionary(for location: CLLocation, timed: Bool) -> [CFString: Any] {
        let coord = location.coordinate
        var gps: [CFString: Any] = [
            kCGImagePropertyGPSLatitude: abs(coord.latitude),
            kCGImagePropertyGPSLatitudeRef: coord.latitude >= 0 ? "N" : "S",
            kCGImagePropertyGPSLongitude: abs(coord.longitude),
            kCGImagePropertyGPSLongitudeRef: coord.longitude >= 0 ? "E" : "W"
        ]
        if timed {
            gps[kCGImagePropertyGPSTimeStamp] = gpsTimeFormatter.string(from: location.timestamp)
            gps[kCGImagePropertyGPSDateStamp] = gpsDateFormatter.string(from: location.timestamp)
        }
        if location.verticalAccuracy >= 0 {
            gps[kCGImagePropertyGPSAltitude] = abs(location.altitude)
            gps[kCGImagePropertyGPSAltitudeRef] = location.altitude < 0 ? 1 : 0
        }
        if location.horizontalAccuracy >= 0 {
            gps[kCGImagePropertyGPSHPositioningError] = location.horizontalAccuracy
        }
        return gps
    }

    private static let exifFormatter: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy:MM:dd HH:mm:ss"
        return f
    }()

    private static let gpsTimeFormatter: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.timeZone = TimeZone(identifier: "UTC")
        f.dateFormat = "HH:mm:ss.SS"
        return f
    }()

    private static let gpsDateFormatter: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.timeZone = TimeZone(identifier: "UTC")
        f.dateFormat = "yyyy:MM:dd"
        return f
    }()
}

// MARK: - Save to the user's Photos library (durable, survives app reinstall)

enum PhotoAlbumSaver {
    static let albumName = "Caretta Friends"

    /// Add a finished JPEG (already written to [fileURL]) into the user's Photos, in a
    /// "Caretta Friends" album. Best-effort & silent on failure — the app copy in Documents still
    /// works; this is the durable, user-owned backup.
    static func save(fileURL: URL) {
        PHPhotoLibrary.requestAuthorization(for: .addOnly) { status in
            guard status == .authorized || status == .limited else { return }
            let album = findOrCreateAlbum()
            PHPhotoLibrary.shared().performChanges({
                guard let req = PHAssetCreationRequest.creationRequestForAssetFromImage(atFileURL: fileURL) else { return }
                if let album, let placeholder = req.placeholderForCreatedAsset {
                    let change = PHAssetCollectionChangeRequest(for: album)
                    change?.addAssets([placeholder] as NSArray)
                }
            }, completionHandler: nil)
        }
    }

    private static func findOrCreateAlbum() -> PHAssetCollection? {
        let opts = PHFetchOptions()
        opts.predicate = NSPredicate(format: "title = %@", albumName)
        if let existing = PHAssetCollection.fetchAssetCollections(with: .album, subtype: .any, options: opts).firstObject {
            return existing
        }
        var placeholder: PHObjectPlaceholder?
        try? PHPhotoLibrary.shared().performChangesAndWait {
            let req = PHAssetCollectionChangeRequest.creationRequestForAssetCollection(withTitle: albumName)
            placeholder = req.placeholderForCreatedAssetCollection
        }
        guard let id = placeholder?.localIdentifier else { return nil }
        return PHAssetCollection.fetchAssetCollections(withLocalIdentifiers: [id], options: nil).firstObject
    }
}
