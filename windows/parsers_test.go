package main

import "testing"

func TestLiveParse(t *testing.T) {
	cases := []string{
		"https://xhslink.com/o/9PUeSmGy17Q",
		"https://v.kuaishou.com/KMsT1aW8",
		"https://v.kuaishou.com/JceLTaRw",
		"https://v.kuaishou.com/ntnhkZ5w",
		"https://v.douyin.com/ENPihftgwxg/",
	}
	for _, c := range cases {
		info, err := Parse(c)
		if err != nil {
			t.Logf("%s ERR %v", c, err)
			continue
		}
		t.Logf("%s -> %s %q qualities=%d images=%d postImages=%v",
			c, info.Platform, info.Title, len(info.Qualities), len(info.ImageURLs), info.HasPostImages)
		for _, q := range info.Qualities {
			t.Logf("  %s", q.Describe())
		}
	}
}
