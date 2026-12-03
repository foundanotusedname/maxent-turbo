/*
Copyright (c) 2016 Steven Phillips, Miro Dudik and Rob Schapire

Permission is hereby granted, free of charge, to any person obtaining
a copy of this software and associated documentation files (the
"Software"), to deal in the Software without restriction, including
without limitation the rights to use, copy, modify, merge, publish,
distribute, sublicense, and/or sell copies of the Software, and to
permit persons to whom the Software is furnished to do so, subject to
the following conditions: 

The above copyright notice and this permission notice shall be
included in all copies or substantial portions of the Software. 

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE
LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION
OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION
WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE. 
*/

package density;

import java.io.*;
import java.nio.charset.Charset;
import java.text.*;
import java.util.*;
import java.util.zip.*;
import java.math.RoundingMode;
import com.macfaq.io.LittleEndianOutputStream;

public class GridWriter {
    public static final int ASC=0, MXE=1, GRD=2, CSV=3;
    int outputFormat;
    boolean scientific = true;
    int minfracdigits = 4, maxfracdigits = 4;
    static String scientificPattern = "0.#####E0";

    Grid grid;
    GridDimension dimension;
    DataOutput out;
    PrintWriter printout;
    double minWritten, maxWritten;
    boolean started, isInt;
    NumberFormat nf;
    String fileName, grdfile, grifile;

    // ASC remains byte-compatible with the existing formatter, but streams a
    // complete row and exactly rounds ordinary scientific Float32 values.
    private static final int ASCII_BUFFER_CHARS = 64 * 1024;
    private StringBuilder asciiRow;
    private char[] asciiBuffer;
    private String asciiNewline, asciiNoData;
    private int asciiNoDataValue;
    private NumberFormat asciiFormatter;
    private DecimalFormat asciiFormatterSnapshot;
    private boolean asciiFastScientific;
    private BufferedOutputStream mxeRawOut, ascRawOut, grdRawOut;
    private GZIPOutputStream mxeHeaderGzip;
    private boolean parallelMxeActive, parallelAscActive, parallelGrdActive;

    static final class EncodedChunk {
	final byte[] bytes;
	final boolean hasValid;
	final double minVal, maxVal;

	EncodedChunk(byte[] bytes, boolean hasValid, double minVal, double maxVal) {
	    this.bytes = bytes;
	    this.hasValid = hasValid;
	    this.minVal = minVal;
	    this.maxVal = maxVal;
	}
    }

    public GridWriter(Grid grid, String fileName, boolean notscientific) throws IOException {
	this(grid, fileName);
	scientific = !notscientific;
    }

    public GridWriter(Grid grid, File file) throws IOException {
	this(grid, file.getPath());
    }

    public GridWriter(Grid grid, String fileName) throws IOException {
	this.grid = grid;
	this.fileName = fileName;
	dimension = grid.getDimension();
	init();
    }

    void init() throws IOException {
	Utils.reportDoing("Writing file " + fileName);
	String lower = fileName.toLowerCase();
	if (lower.endsWith(".asc")) writeASCinit();
	else if (lower.endsWith(".mxe")) writeMXEinit();
	else if (lower.endsWith(".grd") || lower.endsWith(".gri") || lower.endsWith(".bil")) 
	    writeGRDinit();
	else if (lower.endsWith(".csv")) writeCSVinit();
	else {
	    fileName = fileName+".asc";
	    writeASCinit();
	}
    }

    void writeHeader(PrintWriter out, GridDimension dim, int NODATA_value) {
	out.println("ncols         " + dim.ncols);
	out.println("nrows         " + dim.nrows);
	out.println("xllcorner     " + dim.xllcorner);
	out.println("yllcorner     " + dim.yllcorner);
	out.println("cellsize      " + dim.cellsize);
	out.println("NODATA_value  " + NODATA_value);
    }

    void writeMXEinit() throws IOException {
	outputFormat = MXE;
	mxeRawOut = new BufferedOutputStream(new FileOutputStream(fileName), 256 * 1024);
	mxeHeaderGzip = new GZIPOutputStream(mxeRawOut, 64 * 1024);
	ObjectOutputStream out1 = new ObjectOutputStream(mxeHeaderGzip);
	dimension.write(out1);
	out1.writeInt(grid.getNODATA_value());
	out1.writeInt(grid.getType());
	out = out1;
    }

    void writeGRDinit() throws IOException {
	outputFormat = GRD;
	started=false;
	minWritten=maxWritten=0.0;
	String root = (fileName.indexOf(".")==-1) ? fileName : fileName.substring(0, fileName.lastIndexOf("."));
	if (fileName.toLowerCase().endsWith(".bil")) {
	    grdfile = root+".hdr"; grifile = root+".bil";
	}
	else {
	    grdfile = root+".grd"; grifile = root+".gri";
	}
	grdRawOut = new BufferedOutputStream(new FileOutputStream(grifile), 256 * 1024);
	out = new LittleEndianOutputStream(grdRawOut);
    }

    void writeGRDheader() throws IOException {
	PrintWriter outh = Utils.writer(grdfile);
	if (grifile.endsWith(".bil")) {
	    outh.println("BYTEORDER     I");
	    outh.println("LAYOUT        BIL");
	    outh.println("NROWS         " + dimension.getnrows());
	    outh.println("NCOLS         " + dimension.getncols());
	    outh.println("NBANDS        1");
	    outh.println("NBITS         " + grid.getNbits());
	    if (grid.isFloatType())
		outh.println("PIXELTYPE     FLOAT");
	    int rowlength = dimension.getncols() * grid.getNbits()/8;
	    outh.println("BANDROWBYTES  " + rowlength);
	    outh.println("TOTALROWBYTES " + rowlength);
	    outh.println("BANDGAPBYTES  0");
	    outh.println("NODATA        " + (grid.getType()==Grid.UBYTE ? -1 : (int) grid.getNODATA_value()));
	    outh.println("ULXMAP        " + (dimension.getxllcorner() + dimension.getcellsize()/2.0));
	    outh.println("ULYMAP        " + (dimension.getyllcorner() + dimension.getcellsize() * (dimension.getnrows()-0.5)));
	    outh.println("XDIM          " + dimension.getcellsize());
	    outh.println("YDIM          " + dimension.getcellsize());
	}
	else {
	    outh.println("[GeoReference]");
	    outh.println("Columns=" + dimension.getncols());
	    outh.println("Rows=" + dimension.getnrows());
	    outh.println("MinX=" + dimension.getxllcorner());
	    outh.println("MinY=" + dimension.getyllcorner());
	    outh.println("MaxX=" + (dimension.getxllcorner() + dimension.getncols() * dimension.getcellsize()));
	    outh.println("MaxY=" + (dimension.getyllcorner() + dimension.getnrows() * dimension.getcellsize()));
	    outh.println("ResolutionX=" + dimension.getcellsize());
	    outh.println("ResolutionY=" + dimension.getcellsize());
	    outh.println("[Data]");
	    outh.println("DataType=" + grid.getGrdTypeName());
	    outh.println("MinValue=" + minWritten);
	    outh.println("MaxValue=" + maxWritten);
	    // workaround for Diva bug: smaller than NoDataValue considered nodata
	    outh.println("NoDataValue=" + (grid.getType()==Grid.UBYTE ? -1 : grid.getNODATA_value()));
	    outh.println("[General]");
	    outh.println("Creator=MaxEnt");
	    outh.println("Version=" + Utils.version);
	    outh.println("Title=" + grid.getName());
	    outh.println("Created=" + (new Date()).toString());
	}
	outh.close();
    }

    public void close() throws IOException {
	flushAsciiRow();
	if (parallelMxeActive) {
	    if (mxeRawOut != null) {
		mxeRawOut.flush();
		mxeRawOut.close();
	    }
	} else if (out!=null && out instanceof ObjectOutputStream) {
	    ((ObjectOutputStream) out).close();
	}
	if (parallelGrdActive) {
	    if (grdRawOut != null) {
		grdRawOut.flush();
		grdRawOut.close();
	    }
	} else if (out!=null && out instanceof LittleEndianOutputStream) {
	    ((LittleEndianOutputStream) out).close();
	}
	boolean asciiWriteFailed = false;
	if (parallelAscActive) {
	    if (ascRawOut != null) {
		ascRawOut.flush();
		ascRawOut.close();
	    }
	} else if (printout!=null) {
	    printout.close();
	    asciiWriteFailed = outputFormat==ASC && printout.checkError();
	}
	asciiFormatter=null; asciiFormatterSnapshot=null; asciiFastScientific=false;
	asciiRow=null; asciiBuffer=null;
	mxeRawOut=null; mxeHeaderGzip=null; ascRawOut=null; grdRawOut=null;
	parallelMxeActive=false; parallelAscActive=false; parallelGrdActive=false;
	if (outputFormat==GRD && !Utils.interrupt)
	    writeGRDheader();
	if (Utils.interrupt) {
	    String toDelete = (outputFormat==GRD) ? grifile : fileName;
	    File toDeleteFile = new File(toDelete);
	    if (toDeleteFile.exists()) {
		Utils.reportDoing("Interrupted, deleting " + toDelete);
		toDeleteFile.delete();
	    }
	}
	if (asciiWriteFailed) throw new IOException("Error writing ASC output: " + fileName);
    }

    public void writeAll() throws IOException {
	for (int i=0; i<dimension.nrows; i++) {
	    if (Utils.interrupt) {
		close();
		return;
	    }
	    Utils.reportProgress(i*100/(double)dimension.nrows);
	    for (int j=0; j<dimension.ncols; j++)
		write(i,j);
	}
	close();
    }

    public void write(int i, int j) throws IOException {
	switch (outputFormat) {
	case MXE: writeBinary(i,j); break;
	case GRD: writeBinary(i,j); break;
	case CSV: writeCSV(i,j); break;
	case ASC: writeASC(i,j); break;
	default: throw new IOException("Unexpected output format in GridWriter:write");
	}
    }

    void writeBinary(int i, int j) throws IOException {
	boolean hasData = grid.hasData(i,j);
	int type = grid.getType();
	double value = grid.getNODATA_value();
	if (hasData) {
	    // Retain native precision for binary output and evaluate each pixel only once.
	    switch (type) {
	    case Grid.SHORT: value = ((GridShort) grid).evalShort(i,j); break;
	    case Grid.INT: value = ((GridInt) grid).evalInt(i,j); break;
	    case Grid.BYTE: value = ((GridByte) grid).evalByte(i,j); break;
	    case Grid.UBYTE: value = ((GridUbyte) grid).evalUbyte(i,j); break;
	    case Grid.DOUBLE: value = ((GridDouble) grid).evalDouble(i,j); break;
	    default: value = grid.eval(i,j); break;
	    }
	    // Headers historically use grid.eval's float rounding, even for INT/DOUBLE.
	    double val = (float) value;
	    if (!started || val<minWritten) minWritten=val;
	    if (!started || val>maxWritten) maxWritten=val;
	    started = true;
	}
	switch (type) {
	case Grid.SHORT: 
	    out.writeShort((int) value);
	    break;
	case Grid.INT: 
	    out.writeInt((int) value);
	    break;
	case Grid.BYTE:
	    if (outputFormat==GRD) // make signed byte into short
		out.writeShort((int) value);
	    else 
		out.writeByte((int) value);
	    break;
	case Grid.UBYTE:
	    if (hasData) {
		short val = (short) value;
		if (outputFormat==GRD) // diva 5.2.0.2 barfs on INT1B, so make byte into short
		    out.writeShort(val);
		else 
		    out.writeByte(val>127 ? val-256 : val);
	    }
	    else {
		if (outputFormat==GRD)
		    out.writeShort(-1); // diva thinks everything is nodata if NODATAvalue = 255
		else 
		    out.writeByte(grid.getNODATA_value());
	    }
	    break;
	case Grid.FLOAT:
	    out.writeFloat((float) value);
	    break;
	case Grid.DOUBLE:
	    out.writeDouble(value);
	    break;
	}
    }

    NumberFormat getNF(Grid grid) {
	NumberFormat nf = NumberFormat.getNumberInstance(Locale.US);
	nf.setGroupingUsed(false);
	if (scientific && (grid.getTypeName().equals("FLOAT") || 
			   grid.getTypeName().equals("DOUBLE"))) {
	    ((DecimalFormat) nf).applyPattern(scientificPattern);
	}
	else {
	    nf.setMinimumFractionDigits(minfracdigits);
	    nf.setMaximumFractionDigits(maxfracdigits);
	}
	return nf;
    }

    void writeCSVinit() throws IOException {
	outputFormat = CSV;
	printout = Utils.writer(fileName);
	if (dimension.coordNames!=null)
	    printout.print(dimension.coordNames[0] + "," + dimension.coordNames[1] + ",");
	printout.println(grid.name);
    }

    void writeCSV(int i, int j) throws IOException {
	if (dimension.coords!=null)
	    printout.print(dimension.coords[j][0] + "," + dimension.coords[j][1]+",");
	if (grid.hasData(i,j))
	    printout.println(grid.eval(i,j)); // nf.format(grid.eval(r,c)));
	else
	    printout.println(grid.getNODATA_value());
    }
    
    void writeASCinit() throws IOException {
	outputFormat = ASC;
	ascRawOut = new BufferedOutputStream(new FileOutputStream(fileName), 256 * 1024);
	printout = new PrintWriter(ascRawOut);
	writeHeader(printout, dimension, grid.getNODATA_value());
	nf = getNF(grid);
	isInt = grid instanceof GridByte || grid instanceof GridUbyte || grid instanceof GridInt || grid instanceof GridShort;
	asciiRow = new StringBuilder((int) Math.max(32,
		Math.min((long) dimension.ncols * 12, ASCII_BUFFER_CHARS)));
	asciiNewline = System.lineSeparator();
    }

    void writeASC(int i, int j) throws IOException {
	if (j!=0) asciiRow.append(' ');
	if (grid.hasData(i,j)) {
	    if (isInt) asciiRow.append((int) grid.eval(i,j));
	    else appendAscii(grid.eval(i,j));
	}
	else {
	    int missing = grid.getNODATA_value();
	    if (asciiNoData==null || missing!=asciiNoDataValue) {
		asciiNoDataValue=missing; asciiNoData=Integer.toString(missing);
	    }
	    asciiRow.append(asciiNoData);
	}
	if (j==dimension.ncols-1) asciiRow.append(asciiNewline);
	if (j==dimension.ncols-1 || asciiRow.length()>=ASCII_BUFFER_CHARS) flushAsciiRow();
    }

    private void prepareAsciiFormatter() {
	asciiFormatter = nf;
	asciiFormatterSnapshot = null;
	asciiFastScientific = false;
	// Custom NumberFormat implementations may have observable per-call state.
	if (nf.getClass()!=DecimalFormat.class) return;
	DecimalFormat format = (DecimalFormat) nf;
	DecimalFormatSymbols symbols = format.getDecimalFormatSymbols();
	asciiFastScientific = format.toPattern().equals("0.#####E0") &&
	    format.getRoundingMode()==RoundingMode.HALF_EVEN && format.getMultiplier()==1 &&
	    !format.isDecimalSeparatorAlwaysShown() &&
	    symbols.getDecimalSeparator()=='.' && symbols.getZeroDigit()=='0' &&
	    symbols.getMinusSign()=='-' && symbols.getExponentSeparator().equals("E");
	asciiFormatterSnapshot = (DecimalFormat) format.clone();
    }

    private void appendAscii(float value) {
	if (nf!=asciiFormatter || (asciiFormatterSnapshot!=null &&
		(nf.getRoundingMode()!=asciiFormatterSnapshot.getRoundingMode() ||
		 ((DecimalFormat) nf).isDecimalSeparatorAlwaysShown()!=asciiFormatterSnapshot.isDecimalSeparatorAlwaysShown() ||
		 !nf.equals(asciiFormatterSnapshot)))) prepareAsciiFormatter();
	if (!asciiFastScientific || !ExactScientificFormatter.append(value,asciiRow))
	    asciiRow.append(nf.format(value));
    }

    private void flushAsciiRow() {
	if (asciiRow==null || asciiRow.length()==0) return;
	int length = asciiRow.length();
	if (asciiBuffer==null || asciiBuffer.length<length) asciiBuffer = new char[asciiRow.capacity()];
	asciiRow.getChars(0, length, asciiBuffer, 0);
	printout.write(asciiBuffer, 0, length);
	asciiRow.setLength(0);
    }


    boolean prepareParallelEncode() throws IOException {
	int type = grid.getType();
	if (outputFormat == MXE && type == Grid.FLOAT && mxeHeaderGzip != null && mxeRawOut != null) {
	    ((ObjectOutputStream) out).flush();
	    mxeHeaderGzip.finish();
	    mxeRawOut.flush();
	    parallelMxeActive = true;
	    return true;
	}
	if (outputFormat == ASC && printout != null && ascRawOut != null) {
	    flushAsciiRow();
	    printout.flush();
	    ascRawOut.flush();
	    if (nf != asciiFormatter) prepareAsciiFormatter();
	    if (asciiNoData == null || asciiNoDataValue != grid.getNODATA_value()) {
		asciiNoDataValue = grid.getNODATA_value();
		asciiNoData = Integer.toString(asciiNoDataValue);
	    }
	    parallelAscActive = true;
	    return true;
	}
	if (outputFormat == GRD && type == Grid.FLOAT && grdRawOut != null) {
	    ((com.macfaq.io.LittleEndianOutputStream) out).flush();
	    grdRawOut.flush();
	    parallelGrdActive = true;
	    return true;
	}
	return false;
    }

    EncodedChunk encodeChunkFloat(float[] values, boolean[] valid, int offset, int rows, int cols) throws IOException {
	int n = rows * cols;
	if (n <= 0) return new EncodedChunk(new byte[0], false, 0.0, 0.0);
	int nodata = grid.getNODATA_value();
	if (parallelMxeActive) {
	    int byteLen = n * 4;
	    int nodataBits = Float.floatToRawIntBits((float) nodata);
	    ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(1024, byteLen / 3));
	    boolean localStarted = false;
	    double localMin = 0.0, localMax = 0.0;
	    GZIPOutputStream gz = new GZIPOutputStream(baos, 16 * 1024);
	    try {
		byte[] buf = new byte[Math.min(64 * 1024, byteLen + 5)];
		buf[0] = (byte) ObjectStreamConstants.TC_BLOCKDATALONG;
		buf[1] = (byte) (byteLen >>> 24);
		buf[2] = (byte) (byteLen >>> 16);
		buf[3] = (byte) (byteLen >>> 8);
		buf[4] = (byte) byteLen;
		int pos = 5;
		for (int i = 0; i < n; i++) {
		    int idx = offset + i;
		    int bits;
		    if (valid[idx]) {
			float fv = values[idx];
			double dv = fv;
			if (!localStarted || dv < localMin) localMin = dv;
			if (!localStarted || dv > localMax) localMax = dv;
			localStarted = true;
			bits = Float.floatToRawIntBits(fv);
		    } else {
			bits = nodataBits;
		    }
		    if (pos + 4 > buf.length) {
			gz.write(buf, 0, pos);
			pos = 0;
		    }
		    buf[pos++] = (byte) (bits >>> 24);
		    buf[pos++] = (byte) (bits >>> 16);
		    buf[pos++] = (byte) (bits >>> 8);
		    buf[pos++] = (byte) bits;
		}
		if (pos > 0) gz.write(buf, 0, pos);
	    } finally {
		gz.close();
	    }
	    return new EncodedChunk(baos.toByteArray(), localStarted, localMin, localMax);
	}
	if (parallelGrdActive) {
	    byte[] buf = new byte[n * 4];
	    int nodataBits = Float.floatToRawIntBits((float) nodata);
	    boolean localStarted = false;
	    double localMin = 0.0, localMax = 0.0;
	    int pos = 0;
	    for (int i = 0; i < n; i++) {
		int idx = offset + i;
		int bits;
		if (valid[idx]) {
		    float fv = values[idx];
		    double dv = fv;
		    if (!localStarted || dv < localMin) localMin = dv;
		    if (!localStarted || dv > localMax) localMax = dv;
		    localStarted = true;
		    bits = Float.floatToRawIntBits(fv);
		} else {
		    bits = nodataBits;
		}
		buf[pos++] = (byte) bits;
		buf[pos++] = (byte) (bits >>> 8);
		buf[pos++] = (byte) (bits >>> 16);
		buf[pos++] = (byte) (bits >>> 24);
	    }
	    return new EncodedChunk(buf, localStarted, localMin, localMax);
	}
	if (parallelAscActive) {
	    StringBuilder sb = new StringBuilder(Math.max(256, n * 10));
	    NumberFormat localNf = null;
	    String noDataStr = asciiNoData;
	    boolean fastSci = asciiFastScientific;
	    boolean intMode = isInt;
	    String newline = asciiNewline;
	    for (int r = 0; r < rows; r++) {
		int base = offset + r * cols;
		for (int c = 0; c < cols; c++) {
		    if (c != 0) sb.append(' ');
		    int idx = base + c;
		    if (valid[idx]) {
			if (intMode) sb.append((int) values[idx]);
			else if (!fastSci || !ExactScientificFormatter.append(values[idx], sb)) {
			    if (localNf == null) localNf = (NumberFormat) nf.clone();
			    sb.append(localNf.format(values[idx]));
			}
		    } else {
			sb.append(noDataStr);
		    }
		}
		sb.append(newline);
	    }
	    int len = sb.length();
	    byte[] bytes = new byte[len];
	    boolean allAscii = true;
	    for (int i = 0; i < len; i++) {
		char ch = sb.charAt(i);
		if (ch >= 128) { allAscii = false; break; }
		bytes[i] = (byte) ch;
	    }
	    if (!allAscii) bytes = sb.toString().getBytes(Charset.defaultCharset());
	    return new EncodedChunk(bytes, false, 0.0, 0.0);
	}
	throw new IllegalStateException("Parallel encoding not prepared for " + fileName);
    }

    void writeEncodedChunk(EncodedChunk chunk) throws IOException {
	if (chunk == null) return;
	if (chunk.hasValid) {
	    if (!started || chunk.minVal < minWritten) minWritten = chunk.minVal;
	    if (!started || chunk.maxVal > maxWritten) maxWritten = chunk.maxVal;
	    started = true;
	}
	if (chunk.bytes.length == 0) return;
	if (parallelMxeActive) mxeRawOut.write(chunk.bytes);
	else if (parallelAscActive) ascRawOut.write(chunk.bytes);
	else if (parallelGrdActive) grdRawOut.write(chunk.bytes);
    }

    void writeStripFloat(float[] values, boolean[] valid, int rows, int cols) throws IOException {
	int nodata = grid.getNODATA_value();
	int type = grid.getType();
	if ((outputFormat == MXE || outputFormat == GRD) && type == Grid.FLOAT) {
	    for (int i = 0; i < rows * cols; i++) {
		double value = nodata;
		if (valid[i]) {
		    value = values[i];
		    double val = (float) value;
		    if (!started || val < minWritten) minWritten = val;
		    if (!started || val > maxWritten) maxWritten = val;
		    started = true;
		}
		out.writeFloat((float) value);
	    }
	    return;
	}
	for (int r = 0; r < rows; r++) {
	    int base = r * cols;
	    for (int c = 0; c < cols; c++) {
		int idx = base + c;
		boolean hasData = valid[idx];
		if (outputFormat == ASC) {
		    if (c != 0) asciiRow.append(' ');
		    if (hasData) {
			if (isInt) asciiRow.append((int) values[idx]);
			else appendAscii(values[idx]);
		    } else {
			if (asciiNoData == null || nodata != asciiNoDataValue) {
			    asciiNoDataValue = nodata;
			    asciiNoData = Integer.toString(nodata);
			}
			asciiRow.append(asciiNoData);
		    }
		    if (c == cols - 1) asciiRow.append(asciiNewline);
		    if (c == cols - 1 || asciiRow.length() >= ASCII_BUFFER_CHARS) flushAsciiRow();
		} else if (outputFormat == CSV) {
		    if (dimension.coords != null)
			printout.print(dimension.coords[c][0] + "," + dimension.coords[c][1] + ",");
		    if (hasData) printout.println(values[idx]);
		    else printout.println(nodata);
		} else {
		    double value = hasData ? values[idx] : nodata;
		    if (hasData) {
			double val = (float) value;
			if (!started || val < minWritten) minWritten = val;
			if (!started || val > maxWritten) maxWritten = val;
			started = true;
		    }
		    switch (type) {
		    case Grid.SHORT: out.writeShort((int) value); break;
		    case Grid.INT: out.writeInt((int) value); break;
		    case Grid.BYTE:
			if (outputFormat == GRD) out.writeShort((int) value);
			else out.writeByte((int) value);
			break;
		    case Grid.UBYTE:
			if (hasData) {
			    short val = (short) value;
			    if (outputFormat == GRD) out.writeShort(val);
			    else out.writeByte(val > 127 ? val - 256 : val);
			} else {
			    out.writeByte(outputFormat == GRD ? -1 : nodata);
			}
			break;
		    case Grid.FLOAT: out.writeFloat((float) value); break;
		    case Grid.DOUBLE: out.writeDouble(value); break;
		    }
		}
	    }
	}
    }

    public static void writeGrids(Grid[] grids, String[] filenames, boolean notscientific) throws IOException {
	int num = grids.length;
	GridWriter[] writers = new GridWriter[num];
	for (int i=0; i<num; i++)
	    writers[i] = new GridWriter(grids[i], filenames[i], notscientific);
	//	Utils.reportDoing("Writing file " + filenames[0]);
	int nr = grids[0].getDimension().getnrows(), nc = grids[0].getDimension().getncols();
	for (int r=0; r<nr; r++) {
	    if (Utils.interrupt) break;
	    Utils.reportProgress((r*100)/(double) nr);
	    for (int c=0; c<nc; c++)
		for (int i=0; i<num; i++)
		    writers[i].write(r,c);
        }
	for (int i=0; i<num; i++)
	    writers[i].close();
    }

}
