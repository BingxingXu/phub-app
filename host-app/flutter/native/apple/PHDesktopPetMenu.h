#pragma once
#import <Cocoa/Cocoa.h>

// Only native menu selections can send these three commands on the helper's status pipe.
@interface PHDesktopPetMenu : NSObject
+ (void)install:(void (^)(NSString *))send;
@end

@implementation PHDesktopPetMenu
+ (void)select:(NSMenuItem *)item {
  void (^action)(void) = item.representedObject;
  action();
}

+ (void)install:(void (^)(NSString *))send {
  NSMenu *bar = NSApp.mainMenu ?: [NSMenu new];
  if (!bar.numberOfItems) {
    NSMenuItem *application = [NSMenuItem new];
    [bar addItem:application];
    NSMenu *commands = [NSMenu new];
    [commands addItemWithTitle:@"关闭窗口" action:@selector(performClose:) keyEquivalent:@"w"];
    [commands addItemWithTitle:@"退出" action:@selector(terminate:) keyEquivalent:@"q"];
    application.submenu = commands;
  }
  NSMenuItem *entry = [[NSMenuItem alloc] initWithTitle:@"角色陪伴" action:nil keyEquivalent:@""];
  [bar addItem:entry];
  NSMenu *menu = [[NSMenu alloc] initWithTitle:@"角色陪伴"];
  entry.submenu = menu;
  for (NSArray<NSString *> *pair in @[@[@"显示桌宠", @"pet show"], @[@"隐藏桌宠", @"pet hide"], @[@"重置桌宠位置", @"pet reset"]]) {
    NSMenuItem *item = [menu addItemWithTitle:pair.firstObject action:@selector(select:) keyEquivalent:@""];
    item.target = self;
    item.representedObject = [^{ send(pair.lastObject); } copy];
  }
  NSApp.mainMenu = bar;
}
@end
