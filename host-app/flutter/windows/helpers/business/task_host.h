#pragma once
#include "roles.h"
#include "../../../../native/rig-runtime/rig.h"
#include <nlohmann/json.hpp>
#include <condition_variable>
#include <chrono>
#include <deque>
#include <memory>
#include <mutex>
#include <thread>

namespace phub::local {
// A single dispatcher serializes the Rust ABI, including close and task
// completions. HTTP workers own only their job, never a page or window.
class TaskHost {
 public:
  using Json = nlohmann::json;
  using Reply = std::function<void(std::string)>;
  using Transport = std::function<Json(const std::string&,const Json&,const std::atomic<bool>&,const Reply&)>;
 private:
  struct Work {
    std::string task,id;
    std::atomic<bool> cancelled{false};
    std::mutex lock;
    std::vector<std::string> chunks;
    Json result;
  };
  struct Page {
    std::string owner,app,instance;
    std::atomic<bool> closed{false};
    // These fields belong solely to the dispatcher.
    bool busy=false;
    std::map<std::string,std::shared_ptr<Work>> jobs;

    Json Call(const char* cmd,Json input=Json::object()) const {
      // Never merge script JSON into this envelope, including for "request".
      input["cmd"]=cmd;
      input["owner"]=owner;
      input["app"]=app;
      input["instance"]=instance;
      const auto bytes=input.dump();
      std::unique_ptr<char,decltype(&phub_task_free)> out(
        phub_task_call(reinterpret_cast<const uint8_t*>(bytes.data()),bytes.size()),phub_task_free);
      if (!out) throw Failure{"runtime"};
      auto response=Json::parse(out.get());
      if (!response.is_object()) throw Failure{"runtime"};
      return response;
    }
  };
  struct Message {
    std::shared_ptr<Page> page;
    std::string text;
    Reply reply;
  };
  const std::string root_;
  const Transport transport_;
  const std::function<void()> wake_;
  std::mutex lock_;
  std::condition_variable ready_;
  bool quitting_=false;
  std::map<std::string,std::shared_ptr<Page>> pages_;
  std::deque<Message> inbox_,outbox_;
  size_t running_=0;
  std::thread thread_;

  void Stop(Page& page) {
    for (auto& job:page.jobs) job.second->cancelled=true;
    running_-=page.jobs.size();
    page.jobs.clear();
    try { page.Call("close"); } catch (...) {}
    page.busy=false;
  }
  void Start(Page& page,Json job) {
    const auto op=job.at("op").get<std::string>();
    auto work=std::make_shared<Work>();
    work->task=job.at("task").get<std::string>();
    if (op=="cancel") {
      const auto it=page.jobs.find(work->task);
      if (it!=page.jobs.end()) {
        it->second->cancelled=true;
        page.jobs.erase(it);
        --running_;
      }
      return;
    }
    work->id=job.at("id").get<std::string>();
    if (running_>=16 || page.jobs.count(work->task)) {
      page.Call("reply",{{"task",work->task},{"id",work->id},{"error","busy"}});
      return;
    }
    page.jobs.emplace(work->task,work);
    ++running_;
    try {
      std::thread([work,job=std::move(job),owner=page.owner,send=transport_] {
        Json result;
        try {
          result=send(owner,job,work->cancelled,[&](std::string chunk) {
            std::lock_guard<std::mutex> guard(work->lock);
            if (work->cancelled) throw Failure{"cancelled"};
            work->chunks.emplace_back(std::move(chunk));
          });
        } catch (Failure error) { result={{"error",error.code}}; }
          catch (...) { result={{"error","model_failed"}}; }
        std::lock_guard<std::mutex> guard(work->lock);
        work->result=std::move(result);
      }).detach();
    } catch (...) { work->result={{"error","unavailable"}}; }
  }
  void Pump(Page& page) {
    // Take cancellation before draining chunks already queued by the worker.
    for (int n=0;n<16 && page.busy && !page.closed;++n) {
      auto packet=page.Call("pump");
      page.busy=packet.at("busy").get<bool>();
      if (!packet.contains("job") || packet.at("job").is_null() || page.closed) break;
      Start(page,std::move(packet.at("job")));
    }
    for (auto it=page.jobs.begin();it!=page.jobs.end();) {
      auto work=it->second;
      Json result;
      std::vector<std::string> chunks;
      {
        std::lock_guard<std::mutex> guard(work->lock);
        chunks.swap(work->chunks);
        result=std::move(work->result);
      }
      for (auto& chunk:chunks) {
        if (page.closed) return;
        const auto response=page.Call("chunk",{{"task",work->task},{"id",work->id},{"text",std::move(chunk)}});
        if (response.at("ok")!=true) { work->cancelled=true; break; }
      }
      if (result.is_null()) { ++it; continue; }
      if (page.closed) return;
      result["task"]=work->task;
      result["id"]=work->id;
      page.Call("reply",std::move(result));
      it=page.jobs.erase(it);
      --running_;
    }
  }
  void Run() {
    bool active=false;
    for (;;) {
      std::deque<Message> requests;
      std::vector<std::shared_ptr<Page>> pages;
      bool quitting;
      {
        std::unique_lock<std::mutex> guard(lock_);
        if (active) ready_.wait_for(guard,std::chrono::milliseconds(20),[&]{return quitting_ || !inbox_.empty();});
        else ready_.wait(guard,[&]{return quitting_ || !inbox_.empty();});
        quitting=quitting_;
        requests.swap(inbox_);
        for (auto& row:pages_) pages.push_back(row.second);
      }
      for (auto& item:requests) {
        auto& page=*item.page;
        if (!item.reply) { Stop(page); continue; }
        if (page.closed) continue;
        try {
          auto result=page.Call("request",{{"root",root_},{"raw",std::move(item.text)}});
          if (result.at("ok")==true) page.busy=true;
          item.text=result.dump();
        } catch (...) { item.text=R"({"ok":false,"error":"runtime"})"; }
        if (page.closed) continue;
        {
          std::lock_guard<std::mutex> guard(lock_);
          outbox_.push_back(std::move(item));
        }
        wake_();
      }
      active=false;
      for (auto& page:pages) {
        if (quitting) { Stop(*page); continue; }
        if (page->closed || (!page->busy && page->jobs.empty())) continue;
        try { Pump(*page); }
        catch (...) { Stop(*page); }
        active=active || page->busy || !page->jobs.empty();
      }
      if (quitting) break;
    }
  }
 public:
  TaskHost(std::string root,Transport transport,std::function<void()> wake)
      :root_(std::move(root)),transport_(std::move(transport)),wake_(std::move(wake)),
       thread_([this]{Run();}) {}
  ~TaskHost() {
    {
      std::lock_guard<std::mutex> guard(lock_);
      quitting_=true;
      for (auto& row:pages_) row.second->closed=true;
    }
    ready_.notify_one();
    thread_.join();
  }
  void Request(const std::string& owner,const std::string& app,const std::string& instance,
               std::string raw,bool foreground,Reply reply) {
    if (owner.empty() || app.empty() || instance.empty() || raw.size()>65536)
      return reply(R"({"ok":false,"error":"invalid_request"})");
    if (!foreground) {
      const auto req=Json::parse(raw,nullptr,false);
      if (!req.is_object() || !req.contains("op") ||
          (req["op"]!="poll" && req["op"]!="resolve" && req["op"]!="cancel"))
        return reply(R"({"ok":false,"error":"background"})");
    }
    std::unique_lock<std::mutex> guard(lock_);
    auto found=pages_.find(instance);
    if (found==pages_.end() && foreground) {
      auto page=std::make_shared<Page>();
      page->owner=owner;
      page->app=app;
      page->instance=instance;
      found=pages_.emplace(instance,page).first;
    }
    if (found==pages_.end() || found->second->owner!=owner || found->second->app!=app ||
        inbox_.size()+outbox_.size()>=64) {
      guard.unlock();
      return reply(R"({"ok":false,"error":"denied"})");
    }
    inbox_.push_back({found->second,std::move(raw),std::move(reply)});
    ready_.notify_one();
  }
  void Close(const std::string& instance) {
    std::lock_guard<std::mutex> guard(lock_);
    auto found=pages_.find(instance);
    if (found==pages_.end()) return;
    found->second->closed=true;
    inbox_.push_front({found->second,{},{}});
    pages_.erase(found);
    ready_.notify_one();
  }
  void Drain() {
    std::deque<Message> results;
    {
      std::lock_guard<std::mutex> guard(lock_);
      results.swap(outbox_);
    }
    for (auto& result:results) if (!result.page->closed) result.reply(std::move(result.text));
  }
};
}  // namespace phub::local
