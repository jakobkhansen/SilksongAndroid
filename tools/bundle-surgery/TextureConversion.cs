using System.Runtime.InteropServices;
using System.Security.Cryptography;
using AssetsTools.NET;
using AssetsTools.NET.Extra;

namespace BundleSurgery;

internal enum TextureMode { Dds, Optimized, Quality }

internal static class TextureConversion
{
    // Unity TextureFormat, not GraphicsFormat. ASTC LDR stores RGBA for both
    // footprints. Leave m_ColorSpace untouched so Unity selects the right view.
    const int Rgba32 = 4, Dxt1 = 10, Dxt5 = 12, Bc7 = 25, Astc4 = 48, Astc6 = 50;
    static readonly Lazy<HashSet<string>> Scenery = new(() =>
    {
        using var reader = new StreamReader(typeof(TextureConversion).Assembly
            .GetManifestResourceStream("BundleSurgery.scenery.sha256")!);
        var entries = new HashSet<string>(StringComparer.Ordinal);
        while (reader.ReadLine() is string line) entries.Add(line);
        return entries;
    });

    [DllImport("texturecodec", EntryPoint = "encode_strip", CallingConvention = CallingConvention.Cdecl)]
    static extern unsafe int EncodeStrip(byte* source, byte* dest, int width, int height,
                                         int format, int block, int srgb);

    // The Android Mono host runs the tool out of external storage. Load only
    // the native code installed by Android, never a library beside the depot.
    internal static TextureMode Parse(string? option)
    {
        var mode = option switch
        {
            null or "dds" => TextureMode.Dds,
            "optimized" => TextureMode.Optimized,
            "quality" => TextureMode.Quality,
            _ => throw new ArgumentException($"Unknown texture mode: {option}")
        };
        if (mode != TextureMode.Dds && OperatingSystem.IsAndroid())
        {
            string dir = Environment.GetEnvironmentVariable("SILKSONG_NATIVE_DIR")
                ?? throw new InvalidOperationException("Missing APK native library directory");
            NativeLibrary.SetDllImportResolver(typeof(TextureConversion).Assembly,
                (name, _, _) => name == "texturecodec"
                    ? NativeLibrary.Load(Path.Combine(dir, "libtexturecodec.so")) : IntPtr.Zero);
        }
        return mode;
    }

    static bool Eligible(AssetTypeValueField field)
    {
        int format = field["m_TextureFormat"].AsInt;
        // Preserve raw CPU-readable textures, lookup tables and single-channel
        // font data. The game's Crunch-wrapped gradients are not raw BC blocks.
        return (format is Dxt1 or Dxt5 or Bc7 || (format == Rgba32 && !field["m_IsReadable"].AsBool))
            && field["m_ImageCount"].AsInt == 1 && field["m_TextureDimension"].AsInt == 2;
    }

    static int Blocks(int pixels, int block) => (pixels + block - 1) / block;

    static byte[] Encode(AssetTypeValueField field, byte[] source, TextureMode mode)
    {
        int format = field["m_TextureFormat"].AsInt;
        int width = field["m_Width"].AsInt, height = field["m_Height"].AsInt;
        int mips = field["m_MipCount"].AsInt, srgb = field["m_ColorSpace"].AsInt;
        if (width is <= 0 or > 16384 || height is <= 0 or > 16384 || mips is <= 0 or > 15)
            throw new InvalidDataException("Invalid Texture2D dimensions or mip count");

        int block = 4;
        if (mode == TextureMode.Optimized && format == Bc7 && srgb == 1 && mips == 1 &&
            !field["m_IsReadable"].AsBool)
        {
            string key = Convert.ToHexString(SHA256.HashData(source)).ToLowerInvariant()
                + " " + field["m_Name"].AsString;
            if (Scenery.Value.Contains(key)) block = 6;
        }

        int unit = format == Rgba32 ? 1 : 4;
        int bytes = format switch { Rgba32 => 4, Dxt1 => 8, _ => 16 };
        int input = 0, output = 0;
        var levels = new List<(int w, int h, int src, int dst, int srcPitch, int dstPitch)>();
        checked
        {
            for (int i = 0; i < mips; ++i)
            {
                int w = Math.Max(1, width >> i), h = Math.Max(1, height >> i);
                int srcPitch = Blocks(w, unit) * bytes, dstPitch = Blocks(w, block) * 16;
                levels.Add((w, h, input, output, srcPitch, dstPitch));
                input += srcPitch * Blocks(h, unit);
                output += dstPitch * Blocks(h, block);
            }
        }
        if (input != source.Length)
            throw new InvalidDataException($"Unexpected Texture2D size: {source.Length}, expected {input}");

        var result = new byte[output];
        // A multiple of 4 and 6, so strips share neither input nor output blocks.
        const int rows = 96;
        foreach (var level in levels)
        {
            Parallel.For(0, Blocks(level.h, rows), i =>
            {
                int y = i * rows;
                unsafe
                {
                    fixed (byte* src = &source[level.src + y / unit * level.srcPitch])
                    fixed (byte* dst = &result[level.dst + y / block * level.dstPitch])
                    {
                        int status = EncodeStrip(src, dst, level.w, Math.Min(rows, level.h - y),
                                                 format, block, srgb);
                        if (status != 0) throw new IOException($"ASTC encoder returned {status}");
                    }
                }
            });
        }
        field["m_TextureFormat"].AsInt = block == 4 ? Astc4 : Astc6;
        field["m_CompleteImageSize"].AsUInt = (uint)output;
        return result;
    }

    record Texture(AssetFileInfo Info, AssetTypeValueField Field)
    {
        public AssetTypeValueField StreamData => Field["m_StreamData"];
        public long Offset => checked((long)StreamData["offset"].AsULong);
        public int Size => checked((int)StreamData["size"].AsUInt);
    }

    // One new .resS per serialized file. Compact only when every byte is
    // accounted for by Texture2D data and its 16-byte alignment padding.
    // A stream shared with meshes or audio must keep their offsets intact.
    static void Repack(Texture[] textures, Stream input, long start, long size,
                       Stream output, TextureMode mode)
    {
        long end = 0;
        bool compact = true;
        foreach (var t in textures)
        {
            if (t.Offset < end || t.Offset > size - t.Size)
                throw new InvalidDataException("Overlapping or truncated texture stream");
            if (t.Offset != ((end + 15) & ~15L)) compact = false;
            end = t.Offset + t.Size;
        }
        if (size != end && size != ((end + 15) & ~15L)) compact = false;
        if (!compact)
        {
            input.Position = start;
            var buffer = new byte[65536];
            for (long left = size; left > 0; left -= buffer.Length)
            {
                int count = (int)Math.Min(buffer.Length, left);
                input.ReadExactly(buffer, 0, count);
                output.Write(buffer, 0, count);
            }
        }
        foreach (var t in textures)
        {
            bool convert = Eligible(t.Field);
            if (!convert && !compact) continue;
            input.Position = start + t.Offset;
            var data = new byte[t.Size];
            input.ReadExactly(data);
            if (convert) data = Encode(t.Field, data, mode);
            output.Position = !compact && data.Length <= t.Size
                ? t.Offset : (output.Length + 15) & ~15L;
            t.StreamData["offset"].AsULong = (ulong)output.Position;
            t.StreamData["size"].AsUInt = (uint)data.Length;
            output.Write(data);
            t.Info.SetNewData(t.Field);
        }
    }

    internal static bool ConvertFile(AssetsManager manager, AssetsFileInstance file, TextureMode mode,
        AssetBundleFile? bundle, string outputPath, List<FileStream> scratch)
    {
        if (mode == TextureMode.Dds) return false;
        bool changed = false;
        var streamed = new List<Texture>();
        foreach (var info in file.file.GetAssetsOfType(AssetClassID.Texture2D))
        {
            var field = manager.GetBaseField(file, info);
            var t = new Texture(info, field);
            if (t.Size > 0) streamed.Add(t);
            else if (Eligible(field) && field["image data"].AsByteArray is { Length: > 0 } bytes)
            {
                field["image data"].AsByteArray = Encode(field, bytes, mode);
                info.SetNewData(field);
                changed = true;
            }
        }

        foreach (var group in streamed.GroupBy(t => t.StreamData["path"].AsString))
        {
            if (!group.Any(t => Eligible(t.Field))) continue;
            var textures = group.OrderBy(t => t.Offset).ToArray();
            string name = Path.GetFileName(group.Key);
            if (bundle != null)
            {
                var entry = bundle.BlockAndDirInfo.DirectoryInfos.Single(d => d.Name == name);
                if (entry.Replacer != null) throw new InvalidDataException("Shared bundle texture stream");
                // Avoid retaining hundreds of MiB of output in the Mono heap.
                var stream = new FileStream(outputPath + ".textures." + scratch.Count, FileMode.Create,
                    FileAccess.ReadWrite, FileShare.None, 65536, FileOptions.DeleteOnClose);
                scratch.Add(stream);
                Repack(textures, bundle.DataReader.BaseStream, entry.Offset, entry.DecompressedSize, stream, mode);
                entry.Replacer = new ContentReplacerFromStream(stream, 0, checked((int)stream.Length));
            }
            else
            {
                if (name != file.name + ".resS" || group.Key != name)
                    throw new InvalidDataException($"Unexpected loose texture stream: {group.Key}");
                using var input = File.OpenRead(file.path + ".resS");
                using var output = File.Create(outputPath + ".resS");
                Repack(textures, input, 0, input.Length, output, mode);
            }
            changed = true;
        }
        return changed;
    }
}
