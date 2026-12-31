#pragma once
#import <Foundation/Foundation.h>

static NSString *const PHRigPermission = @"允许此应用在本次使用 AI 工具？";
static NSString *const PHRigDisclosure = @"应用可保存自己的 Skill 和文件，向模型发送任务、工具结果和所选素材，接收回答和图片。可能调用应用工具、已开启的搜索及生图服务并多次扣费。关闭应用后授权失效。";

// A hidden page can only service an existing task. Parse the exact same
// request string that the Rust dispatcher receives.
static inline BOOL PHRigBackgroundOperation(NSData *payload) {
    id request = payload ? [NSJSONSerialization JSONObjectWithData:payload options:0 error:nil] : nil;
    id op = [request isKindOfClass:NSDictionary.class] ? request[@"op"] : nil;
    return [@[@"poll", @"cancel", @"resolve"] containsObject:op];
}
