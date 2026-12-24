package com.arc1s.clansync;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/**
 * Turns a game frame into a JPEG for the website: longest edge at most {@link #MAX_EDGE} px, at most
 * {@link #MAX_BYTES} bytes, no metadata beyond the plain JFIF header. Runs off the client thread.
 */
final class ShotEncoder
{
	static final int MAX_EDGE = 1600;
	static final int MAX_BYTES = 1_048_576;
	private static final float[] QUALITIES = {0.80f, 0.70f, 0.60f, 0.50f, 0.40f};

	private ShotEncoder()
	{
	}

	/** The JPEG bytes, or null when the frame is empty or cannot be squeezed under 1 MB. */
	static byte[] encode(BufferedImage frame) throws IOException
	{
		if (frame == null || frame.getWidth() < 16 || frame.getHeight() < 16)
		{
			return null;
		}
		BufferedImage image = scaled(frame, MAX_EDGE);
		for (int round = 0; round < 3; round++)
		{
			for (float quality : QUALITIES)
			{
				byte[] jpeg = jpeg(image, quality);
				if (jpeg.length <= MAX_BYTES)
				{
					return jpeg;
				}
			}
			image = scaled(image, (int) (Math.max(image.getWidth(), image.getHeight()) * 0.75));
		}
		return null;
	}

	/** An RGB copy (JPEG has no alpha) whose longest edge is at most {@code maxEdge}. */
	static BufferedImage scaled(BufferedImage src, int maxEdge)
	{
		int w = src.getWidth();
		int h = src.getHeight();
		double factor = Math.min(1.0, (double) maxEdge / Math.max(w, h));
		int nw = Math.max(1, (int) Math.round(w * factor));
		int nh = Math.max(1, (int) Math.round(h * factor));
		BufferedImage out = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = out.createGraphics();
		try
		{
			g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
			g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
			g.drawImage(src, 0, 0, nw, nh, java.awt.Color.BLACK, null);
		}
		finally
		{
			g.dispose();
		}
		return out;
	}

	private static byte[] jpeg(BufferedImage image, float quality) throws IOException
	{
		Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
		if (!writers.hasNext())
		{
			throw new IOException("No JPEG writer");
		}
		ImageWriter writer = writers.next();
		ByteArrayOutputStream bytes = new ByteArrayOutputStream(256 * 1024);
		try (MemoryCacheImageOutputStream out = new MemoryCacheImageOutputStream(bytes))
		{
			ImageWriteParam param = writer.getDefaultWriteParam();
			param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
			param.setCompressionQuality(quality);
			writer.setOutput(out);
			// No metadata object: only the default JFIF header is written (no EXIF, no location, no comments).
			writer.write(null, new IIOImage(image, null, null), param);
		}
		finally
		{
			writer.dispose();
		}
		return bytes.toByteArray();
	}
}
