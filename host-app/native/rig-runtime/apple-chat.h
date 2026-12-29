#pragma once
#import <Foundation/Foundation.h>

// A native request can start only for exactly the user turn that passed through Rig.
static inline NSString *PHChatPrompt(id content, NSString *jpeg) {
    if (!jpeg) return [content isKindOfClass:NSString.class] ? content : nil;
    if (![content isKindOfClass:NSArray.class] || [content count] != 2) return nil;
    NSArray *parts = content;
    NSString *url = [@"data:image/jpeg;base64," stringByAppendingString:jpeg];
    if (![parts[0][@"type"] isEqual:@"text"] || ![parts[1][@"type"] isEqual:@"image_url"] ||
        ![parts[1][@"image_url"][@"url"] isEqual:url]) return nil;
    NSString *text = parts[0][@"text"];
    return [text isKindOfClass:NSString.class] ? text : nil;
}
