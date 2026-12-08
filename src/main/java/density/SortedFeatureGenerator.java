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

// add correct eval to toFeature

import java.util.*;
import java.io.*;
import java.text.*;

abstract class SortedFeatureGenerator implements FeatureGenerator {
    Feature feature, cachedFeature;
    double beta;
    int numPoints;

    Sample[] samples;
    int numSamples;
    Sample firstSample, lastSample;

    int thrFirst = -1, thrLast = -1;
    public int getFirstIndex() { return thrFirst; }
    public int getLastIndex()  { return thrLast; }

    int[] sortedVals;
    int numVals;

    int[] thrToVal;
    int[] valToThr;
    double[] thr;
    int numThr;
    double minVal, maxVal;

    Feature[] features;
    double[] sampleExpectation;
    double[] sampleDeviation;
    double[] featureExpectations;
    final double[] baseVals;
    int[] revPointIdx;
    double[] revPointVal;
    int[] thrPointStop;
    int[] exportedIndices = new int[16];
    int exportedCount = 0;
    NumberFormat nf = NumberFormat.getNumberInstance();
    
    double eval(int i) { return  ((i<0) ? feature.eval(samples[-i-1]) : feature.eval(i)); }
    double evalCached(int i) { return  ((i<0) ? cachedFeature.eval(samples[-i-1]) : baseVals[i]); }
    boolean isSample(int i) { return (i<0); }
    Sample getSample(int i) { return samples[-i-1]; }
    boolean isPoint(int i) { return (i>=0); }

    /** Stable bottom-up merge sort on primitive indices, preserving exact TimSort tie order. */
    private static void stableSortByKey(int[] idx, double[] keys, int[] idxTmp, double[] keyTmp, int len) {
	for (int width = 1; width < len; width <<= 1) {
	    for (int left = 0; left < len; left += (width << 1)) {
		int mid = Math.min(left + width, len);
		int right = Math.min(left + (width << 1), len);
		int i = left, j = mid, k = left;
		while (i < mid && j < right) {
		    // Matches SampleAndPointComparator: compare(left, right) > 0 iff keys[i] > keys[j].
		    if (keys[i] > keys[j]) {
			idxTmp[k] = idx[j];
			keyTmp[k] = keys[j];
			j++;
		    } else {
			idxTmp[k] = idx[i];
			keyTmp[k] = keys[i];
			i++;
		    }
		    k++;
		}
		while (i < mid) {
		    idxTmp[k] = idx[i];
		    keyTmp[k] = keys[i];
		    i++;
		    k++;
		}
		while (j < right) {
		    idxTmp[k] = idx[j];
		    keyTmp[k] = keys[j];
		    j++;
		    k++;
		}
	    }
	    System.arraycopy(idxTmp, 0, idx, 0, len);
	    System.arraycopy(keyTmp, 0, keys, 0, len);
	}
    }

    protected void initReverseIndex() {
	revPointIdx = new int[numPoints];
	revPointVal = new double[numPoints];
	thrPointStop = new int[numThr];
	int p = 0;
	for (int i = numVals - 1; i >= 0; i--) {
	    int sv = sortedVals[i];
	    if (sv >= 0) {
		revPointIdx[p] = sv;
		revPointVal[p] = baseVals[sv];
		p++;
	    }
	    int iThr = valToThr[i];
	    if (iThr >= 0) {
		thrPointStop[iThr] = p;
	    }
	}
    }

    protected void recordExported(int thrIndex) {
	if (exportedCount == exportedIndices.length) {
	    exportedIndices = Arrays.copyOf(exportedIndices, exportedIndices.length * 2);
	}
	exportedIndices[exportedCount++] = thrIndex;
    }

    static int maxDigits = 6;
    public static double precision(double f) {
	f = Math.abs(f);
	double firstSig = Math.floor(Math.log(f)/Math.log(10));
	double currentPower = Math.pow(10.0, firstSig);
	int lastTwoDigits = 0, currentDigit;
	for (int i=1; i<=maxDigits; i++) {
	    currentDigit  = (int)(f/currentPower);
	    lastTwoDigits = (lastTwoDigits*10+currentDigit) % 100;
	    if (i>=2)
		switch (lastTwoDigits) {
		case 00:
		case 01:
		case 99:
		case 98: return currentPower*50.0;
		}
	    f = f - currentDigit*currentPower;
	    currentPower = currentPower/10.0;
	}
	return currentPower*5.0;
    }

    SortedFeatureGenerator(Sample[] samples_init, Feature feature_init) {
	feature = feature_init;
	beta = feature.beta;
	numPoints = feature.n;
	ArrayList a = new ArrayList();
	for (int i=0; i<samples_init.length; i++)
	    if (feature.hasData(samples_init[i]))
		a.add(samples_init[i]);
	samples = (Sample[]) a.toArray(new Sample[0]);
	numSamples = samples.length;
	numVals = numPoints + numSamples;

	CachedFeature cf = new CachedFeature(feature);
	cachedFeature = cf;
	baseVals = cf.vals;

	sortedVals = new int[numVals];
	double[] sortedKeys = new double[numVals];
	for (int i=0; i<numPoints; i++) {
	    sortedVals[i] = i;
	    sortedKeys[i] = baseVals[i];
	}
	for (int i=0; i<numSamples; i++) {
	    sortedVals[numPoints + i] = -i-1;
	    sortedKeys[numPoints + i] = cf.eval(samples[i]);
	}
	if (numVals > 1) {
	    stableSortByKey(sortedVals, sortedKeys, new int[numVals], new double[numVals], numVals);
	}

	double prec = Double.POSITIVE_INFINITY, currentPrec;
	for (int i=0; i<numVals; i++) {
	    currentPrec = precision(sortedKeys[i]);
	    if (currentPrec < prec)
		prec = currentPrec;
	}

	minVal = sortedKeys[0];
	maxVal = sortedKeys[numVals-1];
	double lastVal = minVal, val;
	numThr = 0;
	for (int i=0; i<numVals; i++) {
	    val = sortedKeys[i];
	    if (val - lastVal > prec) {
		lastVal = val;
		numThr++;
	    }
	}

	thrToVal = new int[numThr];
	valToThr = new int[numVals];
	thr = new double[numThr];
	lastVal = minVal;
	firstSample = null; lastSample = null;
	for (int i=0, iThr=0; i<numVals; i++) {
	    val = sortedKeys[i];
	    if (isSample(sortedVals[i])) {
		lastSample = getSample(sortedVals[i]);
		if (firstSample==null) firstSample = lastSample;
	    }
	    if (val - lastVal > prec) {
		thr[iThr] =(val+lastVal)/2.0;
		lastVal = val;
		thrToVal[iThr] = i;
		valToThr[i] = iThr;
		iThr++;
	    }
	    else
		valToThr[i] = -1;
	}
	//	cachedFeature = null;

	features = new Feature[numThr];
	Arrays.fill(features, null);
	    
	sampleExpectation = new double[numThr];
	sampleDeviation = new double[numThr];
	featureExpectations = new double[numThr];

	nf.setMinimumFractionDigits(8);
	nf.setGroupingUsed(false);
    }

    double getSampleExpectation(int thrIndex) { return sampleExpectation[thrIndex]; }
    double getSampleDeviation(int thrIndex) { return sampleDeviation[thrIndex]; }
    double getExpectation(int thrIndex) { return featureExpectations[thrIndex]; }
    
    double getLambda(int thrIndex) {
	if (features[thrIndex] == null)
	    return 0.0;
	return features[thrIndex].getLambda();
    }
	
    public Feature getFeature(int thrIndex) {
	return features[thrIndex];
    }

    abstract double featureEval(int thrIndex, int i);
    abstract double featureEval(int thrIndex, Sample s);
	
    public Feature toFeature(final int thrIndex) {
	final SortedFeatureGenerator g = this;
	return new Feature() {
		double getLambda()            { return g.getLambda(thrIndex); }
		double getBeta()              { return g.beta; }
		double getSampleExpectation() { return g.getSampleExpectation(thrIndex); }
		double getSampleDeviation()   { return g.getSampleDeviation(thrIndex); }
		double getExpectation()       { return g.getExpectation(thrIndex); }
		public double eval(int i)     { return g.featureEval(thrIndex,i); }
		public double eval(Sample s)         { return g.featureEval(thrIndex,s); }
	    };
    }
}
