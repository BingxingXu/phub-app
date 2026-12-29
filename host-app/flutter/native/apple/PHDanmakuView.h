#import <AVFoundation/AVFoundation.h>
#import <QuartzCore/QuartzCore.h>
#if TARGET_OS_OSX
#import <AppKit/AppKit.h>
typedef NSView PHDanmakuBase;
typedef NSFont PHDanmakuFont;
typedef NSColor PHDanmakuColor;
#else
#import <UIKit/UIKit.h>
typedef UIView PHDanmakuBase;
typedef UIFont PHDanmakuFont;
typedef UIColor PHDanmakuColor;
#endif

// AVSynchronizedLayer evaluates animations against the item's timebase. No JS
// timeupdate, timer or main-thread callback participates in frame delivery.
@interface PHDanmakuView : PHDanmakuBase
- (void)displayItem:(AVPlayerItem *)item rows:(NSArray<NSDictionary *> *)rows;
@end

@implementation PHDanmakuView {
  AVSynchronizedLayer *_clock;
  NSArray<NSDictionary *> *_rows;
  NSMutableDictionary<NSDictionary *,CATextLayer *> *_labels;
  CGSize _size;
}

- (instancetype)initWithFrame:(CGRect)frame {
  if (!(self = [super initWithFrame:frame])) return nil;
#if TARGET_OS_OSX
  self.wantsLayer = YES;
  self.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
#else
  self.userInteractionEnabled = NO;
  self.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
#endif
  self.layer.masksToBounds = YES;
  _labels = [NSMutableDictionary dictionary];
  return self;
}

#if TARGET_OS_OSX
- (BOOL)isFlipped { return YES; }
- (NSView *)hitTest:(NSPoint)point { (void)point; return nil; }
- (void)layout { [super layout]; [self updateLayers]; }
#else
- (void)layoutSubviews { [super layoutSubviews]; [self updateLayers]; }
#endif

- (void)displayItem:(AVPlayerItem *)item rows:(NSArray<NSDictionary *> *)rows {
  if (!item || !rows.count || _clock.playerItem != item) {
    [_clock removeFromSuperlayer];
    _clock.playerItem = nil;
    _clock = nil;
    [_labels removeAllObjects];
  }
  _rows = item ? rows : nil;
  if (!_rows.count) return;
  if (!_clock) {
    _clock = [AVSynchronizedLayer synchronizedLayerWithPlayerItem:item];
    [self.layer addSublayer:_clock];
  }
  [self updateLayers];
}

- (void)updateLayers {
  if (!_clock) return;
  CGSize size = self.bounds.size;
  [CATransaction begin];
  [CATransaction setDisableActions:YES];
  _clock.frame = self.bounds;
  BOOL resized = !CGSizeEqualToSize(size,_size);
  _size = size;
  for (NSDictionary *row in _labels.allKeys) {
    if (!resized && [_rows containsObject:row]) continue;
    [_labels[row] removeFromSuperlayer];
    [_labels removeObjectForKey:row];
  }
  CGFloat fontSize = MIN(24,MAX(15,round(size.width/38)));
  CGFloat top = size.height >= 180 ? 54 : 4;
#if TARGET_OS_OSX
  if (size.width < 384 && size.height >= 150) top = 86; // compact AVKit toolbar
#endif
  CGFloat height = ceil(fontSize*1.45);
  NSInteger lanes = MIN(8,(NSInteger)floor((size.height-top-32)/height));
  if (lanes < 1 || size.width < 60) { [CATransaction commit]; return; }
  static const double travel = 7.0;
  CGFloat width = size.width;
  NSDictionary *attributes = @{NSFontAttributeName:[PHDanmakuFont boldSystemFontOfSize:fontSize],
    NSForegroundColorAttributeName:[PHDanmakuColor whiteColor],
    NSStrokeColorAttributeName:[PHDanmakuColor blackColor], NSStrokeWidthAttributeName:@(-3.0)};
  double previous[8] = {}, previousGap[8] = {};
  for (NSDictionary *row in _rows) {
    double start = [row[@"atMs"] doubleValue]/1000;
    CATextLayer *label = _labels[row];
    NSString *text = row[@"text"];
    CGFloat length = label ? label.bounds.size.width : ceil([text sizeWithAttributes:attributes].width)+6;
    // A faster long comment must not catch a short one before the latter exits.
    double gap = travel * (length + 12) / (width + length);
    NSInteger preferred = label ? (NSInteger)llround((label.position.y-top)/height-.5) : 0;
    NSInteger lane = -1;
    for (NSInteger i=0; i<lanes; ++i) {
      NSInteger slot = (preferred+i)%lanes;
      if (!previousGap[slot] || start-previous[slot] >= MAX(previousGap[slot],gap)) { lane = slot; break; }
    }
    if (lane < 0) {
      [label removeFromSuperlayer];
      [_labels removeObjectForKey:row];
      continue;
    }
    previous[lane] = start;
    previousGap[lane] = gap;
    CGFloat y = top + height*(lane+.5);
    if (label) {
      label.position = CGPointMake(-length/2,y);
      continue;
    }
    label = [CATextLayer layer];
    label.contentsScale = 2;
    label.string = [[NSAttributedString alloc] initWithString:text attributes:attributes];
    label.alignmentMode = kCAAlignmentCenter;
    label.bounds = CGRectMake(0,0,length,height);
    label.position = CGPointMake(-length/2,y);
    label.shadowColor = [PHDanmakuColor blackColor].CGColor;
    label.shadowOffset = CGSizeMake(0,1);
    label.shadowOpacity = .9;
    label.shadowRadius = 1;
    CABasicAnimation *move = [CABasicAnimation animationWithKeyPath:@"position.x"];
    move.fromValue = @(width + length/2);
    move.toValue = @(-length/2);
    move.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionLinear];
    move.beginTime = start > 0 ? start : AVCoreAnimationBeginTimeAtZero;
    move.duration = travel;
    move.removedOnCompletion = NO; // Seeking backwards must reactivate the same label.
    [_clock addSublayer:label];
    [label addAnimation:move forKey:@"scroll"];
    _labels[row] = label;
  }
  [CATransaction commit];
}
@end
