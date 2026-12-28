// IHostServiceHost.aidl  (isolated worker -> host process)
package com.mydeepdesign.phub.service;

interface IHostServiceHost {
  void onEvent(String eventJson);
  void onFailure(String code, String message);
}
