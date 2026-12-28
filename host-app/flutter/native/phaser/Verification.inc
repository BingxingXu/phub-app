// Opt-in integration probe. Input passes through NSWindow, hit testing, backing
// conversion, the normal input queue and Phaser. Never reach into the VM.
// AppKit may register WebKit classes without constructing any WebViews.
// Count distinct, actual views on insertion and at each presentation.
- (void)recordViews:(NSView *)view {
  [_viewClasses addObject:NSStringFromClass(view.class)];
  if ([view isKindOfClass:NSClassFromString(@"WKWebView")] ||
      [view isKindOfClass:NSClassFromString(@"WebView")]) [_webViews addObject:view];
  for (NSView *child in view.subviews) [self recordViews:child];
}

- (void)didAddSubview:(NSView *)view {
  [super didAddSubview:view];
  if (_verify) [self recordViews:view];
}

- (void)sendMouse:(NSEventType)type x:(double)x y:(double)y {
  auto fit = [self viewport];
  auto p = NSMakePoint(fit.frame.origin.x + x * fit.scale, fit.frame.origin.y + y * fit.scale);
  auto location = [self convertPoint:[self convertPointFromBacking:p] toView:nil];
  NSEvent *event = [NSEvent mouseEventWithType:type location:location modifierFlags:0
      timestamp:now() windowNumber:_host.windowNumber context:nil eventNumber:0 clickCount:1 pressure:1];
  [_host sendEvent:event];
}

- (void)tap:(double)x y:(double)y {
  [self sendMouse:NSEventTypeLeftMouseDown x:x y:y];
  [self sendMouse:NSEventTypeLeftMouseUp x:x y:y];
}

- (NSString *)frameHash {
  NSData *bytes = CFBridgingRelease(CGDataProviderCopyData(CGImageGetDataProvider(_image)));
  return digest(bytes);
}

- (void)verifyMinimized {
  fprintf(stderr, "minimized at frame %llu\n", _drawn);
  auto sequence = _drawn;
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC), dispatch_get_main_queue(), ^{
    if (self->_closing) return;
    if (!self->_hidden || self->_dragging || self->_drawn != sequence) {
      [self fail:"minimized-frame-or-pointer"];
      return;
    }
    fprintf(stderr, "restoring after 1s\n");
    [self->_host deminiaturize:nil];
    [self->_host makeKeyAndOrderFront:nil];
    [NSApp activateIgnoringOtherApps:YES];
  });
}

- (void)verifyFrame {
  if (_closing || _hidden || !_snapshots.count) return;
  static double paused, resumed;
  static NSString *frozen;
  static NSUInteger handled;
  if (_presented < 8) return;
  if (!paused) {
    [_host setContentSize:NSMakeSize(732, 460)];
    [self tap:1020 y:54];
    fprintf(stderr, "pause input\n");
    paused = now();
    return;
  }
  if (!resumed) {
    if (!frozen && now() - paused > .2) frozen = [self frameHash];
    if (now() - paused < 3.3) return;
    if (![frozen isEqual:[self frameHash]]) { [self fail:"pause-motion"]; return; }
    [self tap:540 y:363];
    fprintf(stderr, "resume input\n");
    resumed = now();
    return;
  }
  if (now() - resumed < .15 || handled == _snapshots.count) return;
  if ([frozen isEqual:[self frameHash]]) { [self fail:"resume-stalled"]; return; }
  if (!_profile && !_restored) {
    if (!_minimizeRequested) {
      _minimizeRequested = true;
      [self sendMouse:NSEventTypeLeftMouseDown x:540 y:420];
      [self sendMouse:NSEventTypeLeftMouseDragged x:780 y:420];
      dispatch_after(dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC / 10), dispatch_get_main_queue(), ^{
        if (self->_closing) return;
        if (!self->_dragging) { [self fail:"missing-drag"]; return; }
        [self->_host miniaturize:nil];
      });
    }
    return;
  }
  NSDictionary *last = _snapshots.lastObject;
  int round = [last[@"round"] intValue], score = [last[@"score"] intValue];
  if (round != handled / 4 + 1 || score != handled % 4) { [self fail:"score-order"]; return; }
  ++handled;
  if (!_profile) fprintf(stderr, "round %d score %d restored %d\n", round, score, _restored);
  if (score == 0) {
    [self sendMouse:NSEventTypeLeftMouseDown x:540 y:420];
    [self sendMouse:NSEventTypeLeftMouseDragged x:360 y:420];
  } else if (score < 3) {
    [self sendMouse:NSEventTypeLeftMouseDragged x:score == 1 ? 780 : 475 y:420];
  } else {
    [self sendMouse:NSEventTypeLeftMouseUp x:475 y:420];
    if (round == 1 || _profile) {
      [self tap:540 y:363];
    } else {
      if (_settlements.count != 2 || _audioCount != 6) { [self fail:"settlement-or-audio"]; return; }
      _completed = true;
      NSEvent *key = [NSEvent keyEventWithType:NSEventTypeKeyDown location:NSZeroPoint
          modifierFlags:NSEventModifierFlagCommand timestamp:now() windowNumber:_host.windowNumber
          context:nil characters:@"w" charactersIgnoringModifiers:@"w" isARepeat:NO keyCode:13];
      fprintf(stderr, "closing via Cmd+W\n");
      if (![NSApp.mainMenu performKeyEquivalent:key]) {
        _completed = false;
        [self fail:"close-shortcut"];
      }
    }
  }
}

- (void)exportEvidence {
  struct rusage usage = {};
  getrusage(RUSAGE_SELF, &usage);
  std::sort(_intervals.begin(), _intervals.end());
  NSDictionary *data = @{
    @"packageDigest":@(stage->digest), @"engineVersion":@"3.90.0", @"renderer":@"canvas2d",
    @"backend":@"native", @"firstFrameMs":@(_firstMs), @"framesPresented":@(_presented),
    @"snapshots":_snapshots, @"settlements":_settlements, @"audioPlays":@(_audioCount),
    @"minimizeRestored":@(_restored), @"webViewCreates":@(_webViews.count), @"viewClasses":_viewClasses.allObjects,
    @"sessionsOpened":@(_opened), @"sessionsClosed":@(_session.closeCount),
    @"frameIntervalP50Ms":@(_intervals[_intervals.size() / 2]),
    @"frameIntervalP95Ms":@(_intervals[_intervals.size() * 95 / 100]),
    @"frameBytes":@(_slots[0].bytes.size()), @"peakMemoryBytes":@(usage.ru_maxrss)
  };
  NSData *json = [NSJSONSerialization dataWithJSONObject:data options:0 error:nil];
  fprintf(stderr, "%s %.*s\n", _profile ? "PHUB_PROFILE" : "PHUB_VERIFY", (int)json.length, (const char *)json.bytes);
}
