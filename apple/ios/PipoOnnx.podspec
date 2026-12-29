# The 1.15.1 CocoaPods blob was retired. NuGet distributes the same Microsoft
# iOS XCFramework, including arm64 device and arm64 simulator slices.
Pod::Spec.new do |s|
  s.name = 'PipoOnnx'
  s.version = '1.15.1'
  s.summary = 'Microsoft ONNX Runtime for Apple device and simulator builds.'
  s.homepage = 'https://github.com/microsoft/onnxruntime'
  s.authors = { 'Microsoft' => 'onnxruntime@microsoft.com' }
  s.license = { :type => 'MIT', :file => 'LICENSE.txt' }
  s.source = {
    :http => 'https://api.nuget.org/v3-flatcontainer/microsoft.ml.onnxruntime/1.15.1/microsoft.ml.onnxruntime.1.15.1.nupkg',
    :type => 'zip',
    :sha256 => 'da45c9bf6472637fc97eec243eac979cdc3456d0e4380ecfeffdeec75a627431'
  }
  s.platform = :ios, '15.0'
  s.vendored_frameworks = 'runtimes/ios/native/onnxruntime.xcframework'
  s.static_framework = true
  s.libraries = 'c++'
  s.weak_frameworks = 'CoreML'
  s.user_target_xcconfig = { 'OTHER_LDFLAGS' => '$(inherited) -Wl,-u,_OrtGetApiBase' }
end
