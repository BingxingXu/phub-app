#import "../apple/PHDesktopPetMenu.h"

int main() {
  @autoreleasepool {
    [NSApplication sharedApplication];
    [NSApp setActivationPolicy:NSApplicationActivationPolicyAccessory];
    [NSApp finishLaunching];
    NSMutableArray *received = [NSMutableArray array];
    [PHDesktopPetMenu install:^(NSString *command) { [received addObject:command]; }];
    NSMenu *menu = [NSApp.mainMenu itemWithTitle:@"角色陪伴"].submenu;
    if (!menu || menu.numberOfItems != 3) return 1;
    for (NSInteger i = 0; i < menu.numberOfItems; ++i) [menu performActionForItemAtIndex:i];
    if (![received isEqualToArray:@[@"pet show", @"pet hide", @"pet reset"]]) return 2;
    puts("PASS native helper menu and commands");
  }
  return 0;
}
