# Run with PowerShell on Windows to rebuild the multi-resolution application icon.
Add-Type -AssemblyName PresentationFramework
$design = @'
<Viewbox xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation">
  <Border Width="100" Height="100" Background="#1C2328" CornerRadius="23">
    <Canvas RenderTransformOrigin="0.5,0.5">
      <Canvas.RenderTransform><RotateTransform Angle="-45"/></Canvas.RenderTransform>
      <Path Data="M 41 32 H 28 A 18 18 0 0 0 28 68 H 41" Stroke="#65E6C3" StrokeThickness="10" StrokeStartLineCap="Round" StrokeEndLineCap="Round"/>
      <Path Data="M 59 32 H 72 A 18 18 0 0 1 72 68 H 59" Stroke="#F0F4F8" StrokeThickness="10" StrokeStartLineCap="Round" StrokeEndLineCap="Round"/>
      <Path Data="M 34 50 H 66" Stroke="#65E6C3" StrokeThickness="10" StrokeStartLineCap="Round" StrokeEndLineCap="Round"/>
    </Canvas>
  </Border>
</Viewbox>
'@
$sizes = 256,128,64,48,40,32,24,20,16
$images = foreach ($s in $sizes) {
    $view = [System.Windows.Markup.XamlReader]::Parse($design)
    $view.Measure([System.Windows.Size]::new($s,$s))
    $view.Arrange([System.Windows.Rect]::new(0,0,$s,$s))
    $view.UpdateLayout()
    $bmp = [Windows.Media.Imaging.RenderTargetBitmap]::new($s, $s, 96, 96, [Windows.Media.PixelFormats]::Pbgra32)
    $bmp.Render($view)
    $encoder = [Windows.Media.Imaging.PngBitmapEncoder]::new()
    $encoder.Frames.Add([Windows.Media.Imaging.BitmapFrame]::Create($bmp))
    $stream = [System.IO.MemoryStream]::new()
    $encoder.Save($stream)
    ,$stream.ToArray()
    $stream.Dispose()
}
$out = [System.IO.BinaryWriter]::new([System.IO.File]::Create((Join-Path $PSScriptRoot 'ClipBridge.ico')))
try {
    $out.Write([uint16]0)
    $out.Write([uint16]1)
    $out.Write([uint16]$images.Count)
    $offset = 6 + 16 * $images.Count
    for ($i = 0; $i -lt $images.Count; $i++) {
        $out.Write([byte]($sizes[$i] % 256))
        $out.Write([byte]($sizes[$i] % 256))
        $out.Write([uint16]0)
        $out.Write([uint16]1)
        $out.Write([uint16]32)
        $out.Write([uint32]$images[$i].Length)
        $out.Write([uint32]$offset)
        $offset += $images[$i].Length
    }
    foreach ($image in $images) { $out.Write([byte[]]$image) }
} finally { $out.Dispose() }
