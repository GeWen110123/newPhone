create table account(id bigint auto_increment primary key, douyin_id varchar(100), dev_id varchar(100),
 create_time timestamp, update_time timestamp, json_string text, old_string text, old_time timestamp);
create table video(id bigint auto_increment primary key, uid varchar(100), address varchar(255),
 douyin_id varchar(100), content text, video_index bigint, dev_id varchar(100), create_time timestamp,
 video_path varchar(1000), image_path varchar(1000), json_string text, json_path varchar(1000));
create table address_video(uid varchar(100), address varchar(255), video_index bigint, dev_id varchar(100),
 douyin_id varchar(100), create_time timestamp, content text, video_path varchar(1000), image_path varchar(1000),
 json_string text, json_path varchar(1000), follow_count bigint, fans_count bigint, likes_count bigint,
 ip_address varchar(255), primary key(uid,address));
create table comment(id bigint auto_increment primary key, uid varchar(100), user_douyin varchar(100),
 user_uid varchar(100), nickname varchar(255), gender varchar(20), age varchar(20), real_name varchar(255),
 signature text, fans_count varchar(100), follow_count varchar(100), likes_count varchar(100), works_count varchar(100),
 profile_text text, ip_location varchar(255), region varchar(255), touxiang varchar(1000), zhuye varchar(1000),
 comment_text text, reply_to varchar(255), comment_time varchar(255), status varchar(20), create_time timestamp);
create table account_content(id bigint auto_increment primary key, douyin_id varchar(100), create_time timestamp,
 json_string text, update_time timestamp, dev_id varchar(100), count bigint, v_uid varchar(100), account_name varchar(100));
create table address_account_content(id bigint auto_increment primary key, a_v_id varchar(100), douyin_id varchar(100),
 create_time timestamp, json_string text, update_time timestamp, dev_id varchar(100), count bigint, account_name varchar(100));
create table account_follow_user as select * from account_content where 1=0;
create table account_fans_user as select * from account_content where 1=0;
create table account_ip(id bigint auto_increment primary key, douyin_id varchar(100), create_time timestamp, ip_address varchar(255));
create table ai_persona_profile(id bigint auto_increment primary key, douyin_id varchar(100), status varchar(1),
 content text, model varchar(100), error_msg varchar(1000), create_time timestamp, update_time timestamp);
