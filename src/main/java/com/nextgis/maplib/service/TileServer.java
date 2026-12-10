package com.nextgis.maplib.service;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import com.hypertrack.hyperlog.HyperLog;
import com.nextgis.maplib.util.Constants;

import org.gdal.gdal.Band;
import org.gdal.gdal.Dataset;
import org.gdal.gdal.TranslateOptions;
import org.gdal.gdal.WarpOptions;
import org.gdal.gdal.gdal;
import org.gdal.gdalconst.gdalconstConstants;
import org.gdal.osr.CoordinateTransformation;
import org.gdal.osr.SpatialReference;
import org.gdal.osr.osr;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Hashtable;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.Vector;
import java.io.ByteArrayInputStream;
import fi.iki.elonen.NanoHTTPD;

public class TileServer extends NanoHTTPD {

    static String TAG = "GDAL";

    //private double[] boundsMerc;   // {minX, minY, maxX, maxY} in EPSG:3857
    private double[] boundsLonLat; // {west, south, east, north}

    private static final int TILE_SIZE = 256;
    private static final double ORIGIN = 20037508.342789244; // half of word at EPSG:3857
    private final File cacheDir;

    Object synchObj = new Object();

    public TileServer(int port, Context context) {
        super("127.0.0.1", 8080);
        this.cacheDir = context.getCacheDir();
    }


    private static class Layer {
        Dataset source;       // source file
        Dataset ds;           // dataset passed to Warp (VRT for palette)
        int[] bands;          // band indices: 1 (grayscale) or 3 (R, G, B)
        float[] lo, hi;       // stretch limits for each band
        boolean isByte;
    }

    private final Map<Integer, Layer> layers = new HashMap<>();


    public void loadGdalForLayer(int lId, String filePath) {
        synchronized (synchObj) {
            Dataset src = gdal.Open(filePath, gdalconstConstants.GA_ReadOnly);
            if (src == null) {
                Log.e(TAG, "Open failed: " + gdal.GetLastErrorMsg());
                return;
            }

            Layer l = new Layer();
            l.source = l.ds = src;

            // palette -> RGBA
            if (src.GetRasterBand(1).GetRasterColorTable() != null) {
                Vector<String> o = new Vector<>();
                o.add("-of");     o.add("VRT");
                o.add("-expand"); o.add("rgba");
                l.ds = gdal.Translate("/vsimem/pal_" + lId + ".vrt", src, new TranslateOptions(o));
            }

            // which bands to display
            int r = 0, g = 0, b = 0;
            for (int i = 1; i <= l.ds.getRasterCount(); i++) {
                int ci = l.ds.GetRasterBand(i).GetRasterColorInterpretation();
                if (ci == gdalconstConstants.GCI_RedBand) r = i;
                if (ci == gdalconstConstants.GCI_GreenBand) g = i;
                if (ci == gdalconstConstants.GCI_BlueBand) b = i;
            }
            if (r > 0 && g > 0 && b > 0)
                l.bands = new int[]{r, g, b};
            else if (l.ds.getRasterCount() >= 3)
                l.bands = new int[]{1, 2, 3};
            else
                l.bands = new int[]{1};

            l.isByte = l.ds.GetRasterBand(1).getDataType() == gdalconstConstants.GDT_Byte;
            l.lo = new float[l.bands.length];
            l.hi = new float[l.bands.length];
            for (int i = 0; i < l.bands.length; i++) {
                computeStretch(l, i);
                Log.d(TAG, "band " + l.bands[i] + " stretch " + l.lo[i] + ".." + l.hi[i]);
            }

            layers.put(lId, l);
            logDatasetInfo(src);
        }
    }

    /** 2..98 percentiles from a downscaled copy of the raster */
    private void computeStretch(Layer l, int i) {
        Band band = l.ds.GetRasterBand(l.bands[i]);
        int w = Math.min(1024, l.ds.getRasterXSize());
        int h = Math.min(1024, l.ds.getRasterYSize());
        float[] buf = new float[w * h];
        band.ReadRaster(0, 0, l.ds.getRasterXSize(), l.ds.getRasterYSize(),
                w, h, gdalconstConstants.GDT_Float32, buf);

        Double[] nd = new Double[1];
        band.GetNoDataValue(nd);

        int n = 0;
        float max = 0;
        for (float v : buf) {
            if (Float.isNaN(v) || Float.isInfinite(v)) continue;
            if (nd[0] != null ? v == nd[0].floatValue() : v == 0) continue;
            buf[n++] = v;
            max = Math.max(max, v);
        }

        if (l.isByte) {               // do not modify regular 8-bit data
            l.lo[i] = 0;
            l.hi[i] = max <= 1 ? 1 : 255;
            return;
        }
        if (n == 0) { l.lo[i] = 0; l.hi[i] = 1; return; }

        Arrays.sort(buf, 0, n);
        l.lo[i] = buf[(int) (n * 0.02)];
        l.hi[i] = Math.max(buf[(int) (n * 0.98)], l.lo[i] + 1e-6f);
    }

    private static int scale(float v, float lo, float hi) {
        return Math.max(0, Math.min(255, Math.round((v - lo) * 255f / (hi - lo))));
    }

    public void freeGdalForLayer(int lId) {
        synchronized (synchObj) {
            Layer l = layers.remove(lId);
            if (l == null) return;
            if (l.ds != l.source) {
                l.ds.delete();
                gdal.Unlink("/vsimem/pal_" + lId + ".vrt");
            }
            l.source.delete();
        }
    }


    public Double[] getBounds3857(int layerId){
        Layer layer = layers.get(layerId);
        if (layer != null){
            double[] bounds = computeBounds("3857", layer.ds);
            return new Double[]{ bounds[0], bounds[1],bounds[2],bounds[3] };
        }
        return new Double[]{ null,null,null,null};
    }


    public Double[] getBounds4326(int layerId){
        Layer layer = layers.get(layerId);
        if (layer != null){
            double[] bounds = computeBounds("4326", layer.ds);
            return new Double[]{ bounds[0], bounds[1],bounds[2],bounds[3] };
        }
        return new Double[]{ null,null,null,null};
    }

    @Override
    public Response serve(IHTTPSession session) {

        synchronized (synchObj) {

            Log.d("GDAL", "serve");
            String uri = session.getUri();

            // url be like : /layerID/z/x/y.png
            String[] parts = uri.split("/");

            if (parts.length != 5) {
                return newFixedLengthResponse(
                        Response.Status.NOT_FOUND,
                        "text/plain",
                        "Not found");
            }

            try {
                String layerId = parts[1];
                int z = Integer.parseInt(parts[2]);
                int x = Integer.parseInt(parts[3]);
                int y = Integer.parseInt(parts[4].replace(".png", ""));
                Log.d("GDAL", "serve for " + layerId + " " + z + " " + x + " " + y);

                Integer inLayerId = null;
                try {
                    inLayerId = Integer.parseInt(layerId);
                } catch (Exception ex) {
                    Log.e(TAG, ex.toString());
                    HyperLog.e(Constants.TAG, ex.getMessage());
                    return newFixedLengthResponse(
                            Response.Status.NOT_FOUND,
                            "text/plain",
                            "Not found");
                }

                byte[] png = generateTile(inLayerId, z, x, y);

                return newFixedLengthResponse(
                        Response.Status.OK,
                        "image/png",
                        new ByteArrayInputStream(png),
                        png.length);

            } catch (Exception e) {
                Log.e("GDAL", "Tile generation error: " + uri, e);
                return newFixedLengthResponse(
                        Response.Status.INTERNAL_ERROR,
                        "text/plain",
                        "Tile generation error"
                );
            }
        }
    }

    private byte[] generateTile(int layerId,  int z, int x, int y) {


        Layer layer = layers.get(layerId);
        if (layer == null)
            return emptyTilePng();



        // Tile bounds in EPSG:3857 (XYZ, y from top down)
        double tileSpan = (2 * ORIGIN) / (1 << z);
        double minX = -ORIGIN + x * tileSpan;
        double maxX = minX + tileSpan;
        double maxY = ORIGIN - y * tileSpan;
        double minY = maxY - tileSpan;

        String id = UUID.randomUUID().toString();
        String warpedPath = "/vsimem/warp_" + id + ".tif";
        File pngFile = new File(cacheDir, "tile_" + id + ".png");
        String pngPath = pngFile.getAbsolutePath();

        Dataset warped = null;
        Dataset png = null;

        try {
            // 1. Reproject and crop into a 256x256 tile

            Vector<String> warpOpts = new Vector<>();
            warpOpts.add("-of");    warpOpts.add("GTiff");
            warpOpts.add("-t_srs"); warpOpts.add("EPSG:3857");
            warpOpts.add("-te");
            warpOpts.add(String.format(Locale.US, "%.6f", minX));
            warpOpts.add(String.format(Locale.US, "%.6f", minY));
            warpOpts.add(String.format(Locale.US, "%.6f", maxX));
            warpOpts.add(String.format(Locale.US, "%.6f", maxY));
            warpOpts.add("-ts");
            warpOpts.add(String.valueOf(TILE_SIZE));
            warpOpts.add(String.valueOf(TILE_SIZE));
            warpOpts.add("-r");     warpOpts.add("bilinear");
            warpOpts.add("-dstalpha");

            WarpOptions wo = new WarpOptions(warpOpts);

            // Do not use one Dataset simultaneously from multiple threads
            synchronized (layer.ds) {
                warped = gdal.Warp(warpedPath, new Dataset[]{layer.ds}, wo);
            }

            if (warped == null) {
                Log.d("GDAL", "return emptyTilePng " );
                return emptyTilePng();
            }

            int n = TILE_SIZE * TILE_SIZE;
            int count = layer.bands.length;
            float[][] data = new float[count + 1][n];   // last band is alpha

            for (int c = 0; c <= count; c++) {
                int bandNo = c < count ? layer.bands[c] : warped.getRasterCount();
                int rc = warped.GetRasterBand(bandNo).ReadRaster(0, 0, TILE_SIZE, TILE_SIZE,
                        TILE_SIZE, TILE_SIZE, gdalconstConstants.GDT_Float32, data[c]);
                if (rc != 0) return emptyTilePng();
            }

            int[] argb = new int[n];
            for (int i = 0; i < n; i++) {
                int r = scale(data[0][i], layer.lo[0], layer.hi[0]);
                int g = r, b = r;
                if (count == 3) {
                    g = scale(data[1][i], layer.lo[1], layer.hi[1]);
                    b = scale(data[2][i], layer.lo[2], layer.hi[2]);
                }
                float alpha = data[count][i];
                int a = layer.isByte ? (int) alpha : (alpha > 0 ? 255 : 0);
                argb[i] = (a << 24) | (r << 16) | (g << 8) | b;
            }

            Bitmap bmp = Bitmap.createBitmap(argb, TILE_SIZE, TILE_SIZE, Bitmap.Config.ARGB_8888);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
            bmp.recycle();

            warped.delete();
            warped = null;

            byte[] bytes = out.toByteArray();
            saveDebugBytes("tile_bytes_" + z + "_" + x + "_" + y + ".png", bytes);
            logPngStats("z=" + z + " x=" + x + " y=" + y, bytes);

            return bytes;

        } catch (Exception e) {
            Log.d("GDAL", "exception  " );
            Log.e("TileServer", "GDAL: " + gdal.GetLastErrorMsg(), e);

            e.printStackTrace();
            return emptyTilePng();
        } finally {
            if (png != null) png.delete();
            if (warped != null) warped.delete();
            gdal.Unlink(warpedPath);
            pngFile.delete();
            new File(pngPath + ".aux.xml").delete();
        }
    }

    /** Transparent 256x256 PNG, so MapLibre does not report errors */
    private byte[] emptyTilePng() {
        Bitmap bmp = Bitmap.createBitmap(
                TILE_SIZE, TILE_SIZE, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
        bmp.recycle();
        return out.toByteArray();
    }


    private void logDatasetInfo(Dataset dataset) {
        Log.d("GDAL", "GeoTIFF path: " + dataset.GetDescription());
        Log.d("GDAL", "Size: " + dataset.getRasterXSize() + "x" + dataset.getRasterYSize()
                + ", bands=" + dataset.getRasterCount());

        //boundsMerc = computeBounds("3857", dataset);
        boundsLonLat = computeBounds("4326", dataset);

        Log.d("GDAL", String.format(Locale.US,
                "GeoTIFF bounds lon/lat: W=%.5f S=%.5f E=%.5f N=%.5f",
                boundsLonLat[0], boundsLonLat[1], boundsLonLat[2], boundsLonLat[3]));
        Log.d("GDAL", String.format(Locale.US,
                "GeoTIFF center: lon=%.5f lat=%.5f",
                (boundsLonLat[0] + boundsLonLat[2]) / 2,
                (boundsLonLat[1] + boundsLonLat[3]) / 2));


        // 1. Driver: for GeoTIFF and COG it will be "GTiff"
        Log.d(TAG, "Driver: " + dataset.GetDriver().getShortName());

        // 2. Georeferencing
        String wkt = dataset.GetProjection();
        boolean hasCrs = wkt != null && !wkt.isEmpty();
        double[] gt = dataset.GetGeoTransform();
        Log.d(TAG, "CRS exists: " + hasCrs);
        Log.d(TAG, "GeoTransform: " + Arrays.toString(gt));

        // 3. COG indicators
        Band band = dataset.GetRasterBand(1);
        int[] bx = new int[1], by = new int[1];
        band.GetBlockSize(bx, by);
        boolean tiled = bx[0] < dataset.getRasterXSize() && by[0] > 1;
        int overviews = band.GetOverviewCount();

        Log.d(TAG, "Block size: " + bx[0] + "x" + by[0] + ", tiled=" + tiled);
        Log.d(TAG, "Overviews: " + overviews);

        // 4. Structure metadata (COG has LAYOUT=COG here)
        Hashtable<?, ?> md = dataset.GetMetadata_Dict("IMAGE_STRUCTURE");
        Log.d(TAG, "IMAGE_STRUCTURE: " + md);
        Log.d(TAG, "Compression: " + md.get("COMPRESSION"));


    }

    private double[] computeBounds(String targetSrsEpsg, Dataset dataset) {
        double[] gt = dataset.GetGeoTransform();
        int w = dataset.getRasterXSize();
        int h = dataset.getRasterYSize();

        SpatialReference src = new SpatialReference(dataset.GetProjection());
        src.SetAxisMappingStrategy(osr.OAMS_TRADITIONAL_GIS_ORDER);

        SpatialReference dst = new SpatialReference();
        dst.ImportFromEPSG(Integer.parseInt(targetSrsEpsg));
        dst.SetAxisMappingStrategy(osr.OAMS_TRADITIONAL_GIS_ORDER); // always x=lon, y=lat

        CoordinateTransformation ct =
                CoordinateTransformation.CreateCoordinateTransformation(src, dst);

        // 4 raster corners in pixels -> source CRS coordinates -> target CRS coordinates
        int[][] corners = {{0, 0}, {w, 0}, {0, h}, {w, h}};
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;

        Log.d("GDAL","coners size " + corners.length);
        for (int[] c : corners) {
            double sx = gt[0] + c[0] * gt[1] + c[1] * gt[2];
            double sy = gt[3] + c[0] * gt[4] + c[1] * gt[5];
            double[] p = ct.TransformPoint(sx, sy);
            minX = Math.min(minX, p[0]);
            maxX = Math.max(maxX, p[0]);
            minY = Math.min(minY, p[1]);
            maxY = Math.max(maxY, p[1]);
        }
        return new double[]{minX, minY, maxX, maxY};
    }

    private static final boolean DEBUG_SAVE = false;// for check tiles generate

    private void saveDebugBytes(String name, byte[] data) {
        if (!DEBUG_SAVE || cacheDir == null) return;
        try (FileOutputStream out = new FileOutputStream(new File(cacheDir, name))) {
            out.write(data);
        } catch (Exception e) {
            Log.e(TAG, "saveDebugBytes failed", e);
        }
    }

    private void saveDebugTif(Dataset ds, String name) {
        if (!DEBUG_SAVE || cacheDir == null) return;
        Vector<String> opts = new Vector<>();
        opts.add("-of");
        opts.add("GTiff");
        Dataset copy = gdal.Translate(new File(cacheDir, name).getAbsolutePath(), ds,
                new TranslateOptions(opts));
        if (copy != null) {
            copy.FlushCache();
            copy.delete();
        }
    }

    /** Log: how many opaque pixels are in the PNG */
    private void logPngStats(String label, byte[] png) {
        Bitmap bmp =
                BitmapFactory.decodeByteArray(png, 0, png.length);
        if (bmp == null) {
            Log.e(TAG, label + ": PNG DOES NOT DECODE, bytes=" + png.length);
            return;
        }
        int[] px = new int[bmp.getWidth() * bmp.getHeight()];
        bmp.getPixels(px, 0, bmp.getWidth(), 0, 0, bmp.getWidth(), bmp.getHeight());
        int opaque = 0;
        for (int p : px) if ((p >>> 24) != 0) opaque++;
        Log.d(TAG, label + ": " + bmp.getWidth() + "x" + bmp.getHeight()
                + ", bytes=" + png.length + ", opaque pixels=" + opaque + "/" + px.length);
        bmp.recycle();
    }

}