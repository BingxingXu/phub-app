#include "Viewport.h"
#include <cassert>

int main(int argc, const char **argv) {
  @autoreleasepool {
    assert(argc == 2);
    NSData *data = [NSData dataWithContentsOfFile:@(argv[1])];
    NSArray *examples = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
    assert(examples.count);
    for (NSDictionary *example in examples) {
      NSArray *bounds = example[@"rect"], *canvas = example[@"canvas"], *fit = example[@"fit"];
      NSArray *input = example[@"input"];
      id mapped = example[@"mapped"];
      for (CGFloat backing : {1., 1.5, 2.}) {
        Viewport view(NSMakeRect([bounds[0] doubleValue] * backing, [bounds[1] doubleValue] * backing,
            [bounds[2] doubleValue] * backing, [bounds[3] doubleValue] * backing),
            NSMakeSize([canvas[0] doubleValue], [canvas[1] doubleValue]));
        assert(fabs(view.frame.origin.x / backing - [fit[0] doubleValue]) < .001);
        assert(fabs(view.frame.origin.y / backing - [fit[1] doubleValue]) < .001);
        assert(fabs(view.scale / backing - [fit[2] doubleValue]) < .001);
        auto p = view.map(NSMakePoint([input[0] doubleValue] * backing, [input[1] doubleValue] * backing));
        assert(p.has_value() == (mapped != NSNull.null));
        if (p) {
          assert(fabs(p->x - [mapped[0] doubleValue]) < .001);
          assert(fabs(p->y - [mapped[1] doubleValue]) < .001);
        }
      }
    }
    printf("PASS %lu FIT vectors × 3 backing scales\n", (unsigned long)examples.count);
  }
}
