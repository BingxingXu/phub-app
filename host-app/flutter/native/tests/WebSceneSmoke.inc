- (void)smoke {
  [_session visibility:YES];
  [_session.view evaluateJavaScript:@"(()=>{const previous=tt.getStorageSync('probe');"
    "tt.setStorageSync('probe', 'saved');document.querySelector('a.button').click();"
    "return [previous,phubSnapshot.phase,typeof RTCPeerConnection,location.origin];})()"
      completionHandler:^(id result,NSError *error) {
    if (error || ![result[1] isEqual:@"play"] || ![result[2] isEqual:@"undefined"]) {
      report(@"error smoke-play"); [self shutdown]; return;
    }
    report([result[0] isEqual:@"saved"] ? @"smoke restored" : @"smoke initial");
    report([result[3] isEqual:@"null"] ? @"smoke opaque" : @"smoke custom-origin");
    [self->_session visibility:NO];
    [self->_session.view evaluateJavaScript:@"!!document.getElementById('paused')" completionHandler:^(id paused, NSError *problem) {
      if (problem || ![paused boolValue]) { report(@"error smoke-pause"); [self shutdown]; return; }
      report(@"smoke paused");
      [self->_session visibility:YES];
      [self->_session.view evaluateJavaScript:@"document.getElementById('resume').click();"
          "window.open('https://example.invalid');location.href='https://example.invalid';"
            completionHandler:nil];
      dispatch_after(dispatch_time(DISPATCH_TIME_NOW,NSEC_PER_MSEC*350),dispatch_get_main_queue(),^{
        [self->_session.view evaluateJavaScript:@"location.protocol==='phub-game:' && !document.getElementById('paused')"
                            completionHandler:^(id ok,NSError *err){
          report(!err && [ok boolValue] ? @"smoke resumed-navigation-denied" : @"error smoke-resume");
          [self shutdown];
        }];
      });
    }];
  }];
}
