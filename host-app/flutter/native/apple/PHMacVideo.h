#import "PHDirect.h"
#import "PHDanmakuView.h"
#import <AVKit/AVKit.h>

static __weak NSWindow *PHInlineVideoWindow, *PHFullScreenVideoWindow;

@interface PHMacVideo : AVPlayerView <AVPlayerViewDelegate>
@property(nonatomic,copy) void (^firstFrame)(void);
@property(nonatomic,weak) PHDirectPlayer *controller;
@property(nonatomic,readonly) PHDanmakuView *danmaku;
@property(nonatomic,readonly) NSButton *qualityButton;
- (void)displayQualities:(NSArray *)options current:(NSString *)current;
@end
@implementation PHMacVideo {
  NSArray *_options;
  NSString *_current;
}
- (instancetype)init {
  if (!(self = [super initWithFrame:NSZeroRect])) return nil;
  self.delegate = self;
  _qualityButton = [NSButton buttonWithTitle:@"清晰度" target:self action:@selector(showQualities:)];
  _qualityButton.bordered = NO;
  _qualityButton.wantsLayer = YES;
  _qualityButton.layer.backgroundColor = [NSColor colorWithWhite:0 alpha:0.72].CGColor;
  _qualityButton.layer.cornerRadius = 15;
  _qualityButton.contentTintColor = NSColor.whiteColor;
  _qualityButton.lineBreakMode = NSLineBreakByTruncatingTail;
  _qualityButton.hidden = YES;
  _qualityButton.accessibilityLabel = @"清晰度";
  _danmaku = [[PHDanmakuView alloc] initWithFrame:self.bounds];
  [self mountDanmaku];
  [self mountControl:self];
  [self addObserver:self forKeyPath:@"readyForDisplay" options:0 context:nullptr];
  return self;
}
- (void)mountDanmaku {
  // AVKit may defer creation of contentOverlayView until the player is set.
  if (!_danmaku) return;
  NSView *host = self.contentOverlayView;
  if (!host || NSIsEmptyRect(host.bounds)) host = self;
  if (_danmaku.superview != host) {
    [_danmaku removeFromSuperview];
    if (host == self && _qualityButton.superview == self)
      [host addSubview:_danmaku positioned:NSWindowBelow relativeTo:_qualityButton];
    else [host addSubview:_danmaku];
  }
  if (!NSEqualRects(_danmaku.frame,host.bounds)) _danmaku.frame = host.bounds;
}
- (void)setFrameSize:(NSSize)size {
  [super setFrameSize:size];
  [self mountDanmaku];
  if (_qualityButton.superview == self) [self mountControl:self];
}
- (void)mountControl:(NSView *)host {
  if (!host) return;
  if (_qualityButton.superview != host) {
    [_qualityButton removeFromSuperview];
    [host addSubview:_qualityButton positioned:NSWindowAbove relativeTo:nil];
    _qualityButton.autoresizingMask = NSViewMaxXMargin | (host.isFlipped ? NSViewMaxYMargin : NSViewMinYMargin);
  }
  NSSize button = _qualityButton.fittingSize;
  NSSize size = host.bounds.size;
  // AVKit puts its fullscreen control at the leading edge and its volume
  // slider at the trailing edge. Leave both clickable, also after a resize.
  BOOL narrow = size.width < 384;
  CGFloat left = narrow ? 8 : 56;
  CGFloat available = size.width-left-(narrow ? 8 : 216);
  CGFloat width = MIN(MAX(0,available),MIN(196,MAX(112,button.width+18)));
  CGFloat height = MIN(size.height,30);
  CGFloat top = MIN(size.height-height,narrow ? 50 : 9);
  NSRect frame = NSMakeRect(left,host.isFlipped ? top : size.height-top-height,width,height);
  if (!NSEqualRects(_qualityButton.frame,frame)) _qualityButton.frame = frame;
}
- (void)layout {
  [super layout];
  [self mountDanmaku];
  if (_qualityButton.superview == self) [self mountControl:self];
}
- (NSView *)hitTest:(NSPoint)point {
  if (_qualityButton.superview == self && !_qualityButton.hidden &&
      NSPointInRect([self convertPoint:point fromView:self.superview],_qualityButton.frame)) return _qualityButton;
  return [super hitTest:point];
}
- (void)playerViewWillEnterFullScreen:(AVPlayerView *)playerView {
  PHInlineVideoWindow = playerView.window;
}
- (void)playerViewDidEnterFullScreen:(AVPlayerView *)playerView {
  NSWindow *window = playerView.contentOverlayView.window ?: playerView.window;
  PHFullScreenVideoWindow = window;
  [self mountDanmaku];
  [self mountControl:window.contentView ?: self];
}
- (void)playerViewDidExitFullScreen:(AVPlayerView *)playerView {
  (void)playerView;
  PHFullScreenVideoWindow = nil;
  PHInlineVideoWindow = nil;
  [self mountDanmaku];
  [self mountControl:self];
}
- (void)observeValueForKeyPath:(NSString *)key ofObject:(id)object change:(NSDictionary *)change context:(void *)context {
  if (object == self && [key isEqual:@"readyForDisplay"]) {
    if (self.readyForDisplay && _firstFrame) _firstFrame();
  } else [super observeValueForKeyPath:key ofObject:object change:change context:context];
}
- (void)displayQualities:(NSArray *)options current:(NSString *)current {
  [_qualityButton.menu cancelTracking];
  _options = options;
  _current = current;
  _qualityButton.hidden = options.count < 2 || self.controlsStyle == AVPlayerViewControlsStyleNone;
  if (_qualityButton.hidden) {
    self.actionPopUpButtonMenu = nil;
    _qualityButton.menu = nil;
    return;
  }
  NSMenu *menu = [[NSMenu alloc] initWithTitle:@"清晰度"];
  for (NSDictionary *item in options) {
    NSMenuItem *choice = [menu addItemWithTitle:item[@"label"] action:@selector(chooseQuality:) keyEquivalent:@""];
    choice.representedObject = item[@"id"];
    choice.target = self;
    BOOL selected = [current isEqual:item[@"id"]];
    choice.state = selected ? NSControlStateValueOn : NSControlStateValueOff;
    if (selected) {
      NSString *title = [NSString stringWithFormat:@"清晰度 %@ ▾",item[@"label"]];
      _qualityButton.attributedTitle = [[NSAttributedString alloc] initWithString:title attributes:@{
        NSForegroundColorAttributeName:NSColor.whiteColor,
        NSFontAttributeName:[NSFont systemFontOfSize:12 weight:NSFontWeightMedium]
      }];
      _qualityButton.toolTip = _qualityButton.title;
      _qualityButton.accessibilityLabel = _qualityButton.title;
    }
  }
  _qualityButton.menu = menu;
  [self mountControl:_qualityButton.superview ?: self];
}
- (void)setControlsStyle:(AVPlayerViewControlsStyle)style {
  [super setControlsStyle:style];
  if (_qualityButton) [self displayQualities:_options current:_current];
}
- (void)showQualities:(NSButton *)button {
  [button.menu popUpMenuPositioningItem:nil atLocation:NSMakePoint(0,0) inView:button];
}
- (void)chooseQuality:(NSMenuItem *)item {
  if (item.menu == _qualityButton.menu) [_controller selectQuality:item.representedObject reply:nil];
}
- (void)dealloc {
  [self removeObserver:self forKeyPath:@"readyForDisplay"];
  [_qualityButton removeFromSuperview];
}
@end
