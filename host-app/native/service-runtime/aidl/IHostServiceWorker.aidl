// IHostServiceWorker.aidl  (host process -> isolated worker process)
package com.mydeepdesign.phub.service;

import android.os.ParcelFileDescriptor;

interface IHostServiceWorker {
  void start(String instanceName, int heapBytes, int stackBytes, int execSliceMs, boolean restricted);
  boolean loadService(in ParcelFileDescriptor code, int length, String sha256Hex);
  String dispatch(String requestJson);
  void hostResolve(String payloadJson);
  void hostEvent(String payloadJson);
  void setSession(String sessionId, String requestId);
  void close(String reason);
  void destroy();
}
