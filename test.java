import java.util.*;
//两字符串作乘法运算，不允许转换成数字；
//123
//229  2*2=4 i+j=1 存到1位    9*2=18 i+j=3 8存到3位，1存到4位
public class test {
  public static String Calculate(String n1,String n2) {
    Character[] num = new Character[n1.length() + n2.length()];
    for (int i = 0; i < num.length; i++) {
      num[i] = '0';
    }
    for (int i = 0; i < n1.length(); i++) { //i+j作为偏移值，结果偏移i位
      for (int j = 0; j < n2.length(); j++) {
        int cur = (n1.charAt(i) - '0') * (n2.charAt(j) - '0');
        int C = cur / 10;
        int rest = cur % 10;
        num[i + j] = (char) (num[i + j] + rest);
        if (num[i + j] >= '9') {
          num[i + j] = (char) (num[i + j] - 10);
          num[i + j + 1]++;
        }

        num[i + j + 1] = (char) (num[i + j + 1] + C);
        int temp = i + j + 1;
        while (temp < num.length) {
          if (num[temp] >= '9') {
            num[temp] = (char) (num[temp] - 10);
            if (temp + 1 < num.length)
              num[temp + 1]++;
            else
              break;
          }
        }

      }
    }
    String res = "";
    for (int k = 0; k < num.length; k++) {
      res += num[k];
    }
    return res;
  }
  public static void main(String[] args){
    String n1 = "1";
    String n2 = "0";
    System.out.println(Calculate(n1,n2));
  }
}
