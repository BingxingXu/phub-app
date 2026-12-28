// Included only by the opt-in round verification build.
static bool integer(id n, int low, int high) {
  return [n isKindOfClass:NSNumber.class] && CFGetTypeID((__bridge CFTypeRef)n) != CFBooleanGetTypeID()
      && [n doubleValue] == [n intValue] && [n intValue] >= low && [n intValue] <= high;
}

static void verifyRound(GameView *view, NSDictionary *packet, NSDictionary *state, bool snapshot) {
  if (!integer(state[@"score"], 0, 1000000) ||
      !integer(state[@"round"], 1, 10000)) return;
  bool end = [state[@"phase"] isEqual:@"end"];
  if (!end && ![state[@"phase"] isEqual:@"play"]) return;
  if (!snapshot && ![packet[@"name"] isEqual:(end ? @"settlement" : @"score")]) return;
  NSDictionary *score = @{@"round":state[@"round"], @"score":state[@"score"]};
  dispatch_async(dispatch_get_main_queue(), ^{
    if (view->_closing) return;
    if (snapshot && !view->_bridged) {
      view->_bridged = true;
      report("bridge snapshot");
    }
    if (view->_verify) {
      [view->_snapshots addObject:score];
      if (end) [view->_settlements addObject:score];
    }
  });
}
